package tournaments

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log/slog"
	"os"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

type season struct {
	Event                    *v1.SeasonalEvent
	Started, Ended           bool
	PendingStart, PendingEnd bool
	Receipts                 map[string]bool
}

func (s season) active(at time.Time) bool {
	r := s.Event.Rules
	return !at.Before(r.StartsAt.AsTime()) && at.Before(r.EndsAt.AsTime())
}

func (s *Service) validEvent(r *v1.SeasonalEventRules) bool {
	if r == nil || !validID(r.Id) || !validText(r.Name, 64) || !validText(r.Description, 420) ||
		!r.StartsAt.IsValid() || !r.EndsAt.IsValid() || !r.StartsAt.AsTime().Before(r.EndsAt.AsTime()) ||
		r.EndsAt.AsTime().Sub(r.StartsAt.AsTime()) > 365*24*time.Hour ||
		r.XpMultiplier < 0 || r.XpMultiplier > 4 || r.CommunityGoal < 0 || r.CommunityGoal > 10000 ||
		(r.LobbyTheme != "" && !validID(r.LobbyTheme)) ||
		(r.FeaturedGame == "") != (r.FeaturedMode == "") || r.LimitedMode && r.FeaturedGame == "" ||
		(r.FeaturedGame != "" && (!validID(r.FeaturedGame) || !validID(r.FeaturedMode))) ||
		len(r.CatalogProductIds) > 24 {
		return false
	}
	return len(r.CatalogProductIds) == 0 || s.deps.ValidateCatalog != nil && s.deps.ValidateCatalog(r.CatalogProductIds)
}

// LoadSchedule inserts the rules from a JSON array. Existing event IDs retain
// their stored rules so a deployment restart cannot undo an administrative edit.
func (s *Service) LoadSchedule(ctx context.Context, path string) error {
	if path == "" {
		return nil
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	return s.LoadScheduleJSON(ctx, data)
}

// LoadScheduleJSON inserts configured event rules encoded as a JSON array.
func (s *Service) LoadScheduleJSON(ctx context.Context, data []byte) error {
	var entries []json.RawMessage
	if err := json.Unmarshal(data, &entries); err != nil {
		return err
	}
	events := make([]*v1.SeasonalEventRules, 0, len(entries))
	for _, raw := range entries {
		rules := new(v1.SeasonalEventRules)
		if err := protojson.Unmarshal(raw, rules); err != nil {
			return err
		}
		if !s.validEvent(rules) {
			return errors.New("invalid configured seasonal event: " + rules.Id)
		}
		events = append(events, rules)
	}
	for _, rules := range events {
		if _, err := s.putEvent(ctx, rules, true); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) putEvent(ctx context.Context, rules *v1.SeasonalEventRules, bootstrap bool) (*v1.SeasonalEvent, error) {
	now := s.now().UTC()
	var event *v1.SeasonalEvent
	err := edit(ctx, s.db, eventPrefix+rules.Id, func(current *season, found bool) error {
		if found && (bootstrap || proto.Equal(current.Event.Rules, rules)) {
			event = current.Event
			return nil
		}
		if !bootstrap && (!rules.StartsAt.AsTime().After(now) || found && !current.Event.Rules.StartsAt.AsTime().After(now)) {
			return errRPC(connect.CodeFailedPrecondition, "schedule changes are allowed before the event starts")
		}
		event = &v1.SeasonalEvent{Rules: rules}
		*current = season{Event: event}
		return nil
	})
	return event, err
}

func (r rpc) PutSeasonalEvent(ctx context.Context, req *connect.Request[v1.PutSeasonalEventRequest]) (*connect.Response[v1.PutSeasonalEventResponse], error) {
	staff, _, err := r.hostAccess(ctx)
	if err != nil {
		return nil, err
	}
	if !staff {
		return nil, errRPC(connect.CodePermissionDenied, "staff access is required")
	}
	if !r.validEvent(req.Msg.Rules) {
		return nil, errRPC(connect.CodeInvalidArgument, "invalid seasonal event rules")
	}
	event, err := r.putEvent(ctx, req.Msg.Rules, false)
	return connect.NewResponse(&v1.PutSeasonalEventResponse{Event: event}), err
}

func (r rpc) ListSeasonalEvents(ctx context.Context, _ *connect.Request[v1.ListSeasonalEventsRequest]) (*connect.Response[v1.ListSeasonalEventsResponse], error) {
	out := &v1.ListSeasonalEventsResponse{}
	now := r.now()
	err := r.walk(ctx, eventPrefix, func(key string) error {
		season, err := read[season](ctx, r.db, key)
		if err == nil {
			season.Event.Active = season.active(now)
			out.Events = append(out.Events, season.Event)
		}
		return err
	}, nil)
	return connect.NewResponse(out), err
}

// XPMultiplier chooses the largest applicable multiplier at match completion.
func (s *Service) XPMultiplier(ctx context.Context, game, mode string, at time.Time) (int64, error) {
	var multiplier int32 = 1
	err := s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err == nil && current.applies(game, mode, at) {
			multiplier = max(multiplier, current.Event.Rules.XpMultiplier)
		}
		return err
	}, nil)
	return int64(multiplier), err
}

// CatalogAvailability returns availability at a particular instant for all
// event-gated products. Products shared by two events open during either window.
func (s *Service) CatalogAvailability(ctx context.Context, at time.Time) (map[string]bool, error) {
	windows := make(map[string]bool)
	err := s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err == nil {
			for _, id := range current.Event.Rules.CatalogProductIds {
				windows[id] = windows[id] || current.active(at)
			}
		}
		return err
	}, nil)
	return windows, err
}

// ModeAvailability returns availability of explicitly limited matchmaking modes.
func (s *Service) ModeAvailability(ctx context.Context, at time.Time) (map[string]bool, error) {
	windows := make(map[string]bool)
	err := s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err == nil && current.Event.Rules.LimitedMode {
			id := current.Event.Rules.FeaturedGame + "/" + current.Event.Rules.FeaturedMode
			windows[id] = windows[id] || current.active(at)
		}
		return err
	}, nil)
	return windows, err
}

func (s season) applies(game, mode string, at time.Time) bool {
	r := s.Event.Rules
	return s.active(at) && (r.FeaturedGame == "" || (r.FeaturedGame == game && r.FeaturedMode == mode))
}

func (s *Service) progressGoals(ctx context.Context, event *v1.MatchResultEvent) error {
	r := event.GetResult()
	if r.GetResultId() == "" || !event.GetAt().IsValid() || r.DurationSeconds < int64(matchresult.MinDuration/time.Second) {
		return nil
	}
	sum := sha256.Sum256([]byte(event.ServerId + "\x00" + r.ResultId))
	receipt := hex.EncodeToString(sum[:])
	return s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err != nil || current.Event.Progress >= current.Event.Rules.CommunityGoal ||
			!current.applies(r.GameType, r.Mode, event.At.AsTime()) {
			return err
		}
		return edit(ctx, s.db, key, func(state *season, _ bool) error {
			if state.Event.Progress >= state.Event.Rules.CommunityGoal || state.Receipts[receipt] ||
				!state.applies(r.GameType, r.Mode, event.At.AsTime()) {
				return nil
			}
			state.Event.Progress++
			if state.Receipts == nil {
				state.Receipts = make(map[string]bool)
			}
			state.Receipts[receipt] = true
			if state.Event.Progress == state.Event.Rules.CommunityGoal {
				state.Receipts = nil
			}
			return nil
		})
	}, nil)
}

func (s *Service) tickEvents(ctx context.Context, log *slog.Logger) error {
	now := s.now()
	return s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err != nil {
			return err
		}
		if !current.Started && current.active(now) || !current.Ended && !now.Before(current.Event.Rules.EndsAt.AsTime()) {
			err = edit(ctx, s.db, key, func(state *season, _ bool) error {
				if !state.Started && state.active(now) {
					state.Started, state.PendingStart = true, true
				}
				if !state.Ended && !now.Before(state.Event.Rules.EndsAt.AsTime()) {
					state.Ended, state.PendingEnd = true, state.Started
				}
				current = *state
				return nil
			})
			if err != nil {
				return err
			}
		}
		for _, transition := range []struct {
			pending, active bool
			subject         string
		}{
			{current.PendingStart, true, "nexus.seasonal.event.start"},
			{current.PendingEnd, false, "nexus.seasonal.event.end"},
		} {
			if !transition.pending {
				continue
			}
			current.Event.Active = transition.active
			if err := publish(ctx, s.deps.Publish, transition.subject, &v1.SeasonalEventTransition{Event: current.Event}); err != nil {
				return err
			}
			if err := edit(ctx, s.db, key, func(state *season, _ bool) error {
				if transition.active {
					state.PendingStart = false
				} else {
					state.PendingEnd = false
				}
				return nil
			}); err != nil {
				return err
			}
		}
		return nil
	}, log)
}
