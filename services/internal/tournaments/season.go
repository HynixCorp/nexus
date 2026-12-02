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
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

type season struct {
	Event                    *v1.SeasonalEvent
	Started, Ended           bool
	PendingStart, PendingEnd bool
	Receipts                 map[string]bool
	CanceledAt               time.Time    `json:",omitzero"`
	Audit                    []auditEntry `json:",omitempty"`
}

func (s season) active(at time.Time, maxDuration time.Duration) bool {
	r := s.Event.Rules
	return !at.Before(r.StartsAt.AsTime()) && at.Before(s.end(maxDuration)) && !s.canceled(at)
}

func (s season) end(maxDuration time.Duration) time.Time {
	rules := s.Event.Rules
	allowed := rules.StartsAt.AsTime().Add(maxDuration)
	if actual := rules.EndsAt.AsTime(); actual.Before(allowed) {
		return actual
	}
	return allowed
}

func (s season) canceled(at time.Time) bool {
	return !s.CanceledAt.IsZero() && !at.Before(s.CanceledAt)
}

func (s *Service) validEvent(r *v1.SeasonalEventRules) bool {
	if r == nil || !validID(r.Id) || !validText(r.Name, 64) || !validText(r.Description, 420) ||
		!r.StartsAt.IsValid() || !r.EndsAt.IsValid() || !r.StartsAt.AsTime().Before(r.EndsAt.AsTime()) ||
		r.EndsAt.AsTime().Sub(r.StartsAt.AsTime()) > s.config.MaxEventDuration ||
		r.XpMultiplier < 0 || int(r.XpMultiplier) > s.config.MaxEventXP || r.CommunityGoal < 0 || r.CommunityGoal > 10000 ||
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
	var entries []map[string]json.RawMessage
	if err := json.Unmarshal(data, &entries); err != nil {
		return err
	}
	events := make([]*v1.SeasonalEventRules, 0, len(entries))
	for _, entry := range entries {
		var confirmed bool
		if raw, ok := entry["confirmLimitedMode"]; ok {
			if err := json.Unmarshal(raw, &confirmed); err != nil {
				return err
			}
		}
		delete(entry, "confirmLimitedMode")
		raw, err := json.Marshal(entry)
		if err != nil {
			return err
		}
		rules := new(v1.SeasonalEventRules)
		if err := protojson.Unmarshal(raw, rules); err != nil {
			return err
		}
		if !s.validEvent(rules) {
			return errors.New("invalid configured seasonal event: " + rules.Id)
		}
		if rules.LimitedMode && !confirmed {
			return errors.New("configured limited mode requires confirmLimitedMode for " + rules.Id)
		}
		events = append(events, rules)
	}
	for _, rules := range events {
		if _, err := s.putEvent(ctx, rules, true, "configured-schedule"); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) putEvent(ctx context.Context, rules *v1.SeasonalEventRules, bootstrap bool, actor string) (*v1.SeasonalEvent, error) {
	now := s.now().UTC()
	var event *v1.SeasonalEvent
	err := edit(ctx, s.db, eventPrefix+rules.Id, func(current *season, found bool) error {
		if found && bootstrap {
			event = current.Event
			return nil
		}
		if found && !current.CanceledAt.IsZero() {
			return errRPC(connect.CodeFailedPrecondition, "a canceled event cannot be rescheduled")
		}
		if found && proto.Equal(current.Event.Rules, rules) {
			event = current.Event
			return nil
		}
		if !bootstrap && (!rules.StartsAt.AsTime().After(now) || found && !current.Event.Rules.StartsAt.AsTime().After(now)) {
			return errRPC(connect.CodeFailedPrecondition, "schedule changes are allowed before the event starts")
		}
		event = &v1.SeasonalEvent{Rules: rules}
		action := "schedule"
		if found {
			action = "reschedule"
		}
		*current = season{Event: event, Audit: append(current.Audit, auditEntry{
			Action: action, Actor: actor, At: now, Season: rules,
		})}
		return nil
	})
	return event, err
}

func (r rpc) PutSeasonalEvent(ctx context.Context, req *connect.Request[v1.PutSeasonalEventRequest]) (*connect.Response[v1.PutSeasonalEventResponse], error) {
	access, err := r.hostAccess(ctx)
	if err != nil {
		return nil, err
	}
	if access.rank < roles.Admin {
		return nil, errRPC(connect.CodePermissionDenied, "administrator access is required")
	}
	msg := req.Msg
	actor := caller(ctx).principal()
	if msg.CancelEventId != "" {
		if msg.Rules != nil || msg.ConfirmLimitedMode || !validID(msg.CancelEventId) {
			return nil, errRPC(connect.CodeInvalidArgument, "provide only a valid event ID to cancel")
		}
		event, err := r.cancelEvent(ctx, msg.CancelEventId, actor)
		return connect.NewResponse(&v1.PutSeasonalEventResponse{Event: event}), err
	}
	if !r.validEvent(msg.Rules) {
		return nil, errRPC(connect.CodeInvalidArgument, "invalid seasonal event rules")
	}
	if msg.Rules.LimitedMode && !msg.ConfirmLimitedMode {
		return nil, errRPC(connect.CodeFailedPrecondition, "limited mode requires explicit confirmation")
	}
	event, err := r.putEvent(ctx, msg.Rules, false, actor)
	return connect.NewResponse(&v1.PutSeasonalEventResponse{Event: event}), err
}

func (s *Service) cancelEvent(ctx context.Context, id, actor string) (*v1.SeasonalEvent, error) {
	now := s.now().UTC()
	var event *v1.SeasonalEvent
	err := edit(ctx, s.db, eventPrefix+id, func(current *season, found bool) error {
		if !found {
			return errRPC(connect.CodeNotFound, "seasonal event not found")
		}
		event = current.Event
		if !current.CanceledAt.IsZero() {
			return nil
		}
		if !now.Before(current.end(s.config.MaxEventDuration)) {
			return errRPC(connect.CodeFailedPrecondition, "the seasonal event has ended")
		}
		current.CanceledAt = now
		current.Audit = append(current.Audit, auditEntry{Action: "cancel", Actor: actor, At: now, Season: event.Rules})
		event.Active = false
		return nil
	})
	return event, err
}

func (r rpc) ListSeasonalEvents(ctx context.Context, _ *connect.Request[v1.ListSeasonalEventsRequest]) (*connect.Response[v1.ListSeasonalEventsResponse], error) {
	out := &v1.ListSeasonalEventsResponse{}
	now := r.now()
	err := r.walk(ctx, eventPrefix, func(key string) error {
		season, err := read[season](ctx, r.db, key)
		if err == nil && season.CanceledAt.IsZero() {
			season.Event.Active = season.active(now, r.config.MaxEventDuration)
			season.Event.Rules.EndsAt = stamp(season.end(r.config.MaxEventDuration))
			season.Event.Rules.XpMultiplier = min(season.Event.Rules.XpMultiplier, int32(r.config.MaxEventXP))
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
		if err == nil && current.applies(game, mode, at, s.config.MaxEventDuration) {
			multiplier = max(multiplier, current.Event.Rules.XpMultiplier)
		}
		return err
	}, nil)
	return min(int64(multiplier), int64(s.config.MaxEventXP)), err
}

// CatalogAvailability returns availability at a particular instant for all
// event-gated products. Products shared by two events open during either window.
func (s *Service) CatalogAvailability(ctx context.Context, at time.Time) (map[string]bool, error) {
	windows := make(map[string]bool)
	err := s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err == nil && !current.canceled(at) {
			for _, id := range current.Event.Rules.CatalogProductIds {
				windows[id] = windows[id] || current.active(at, s.config.MaxEventDuration)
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
			windows[id] = windows[id] || current.active(at, s.config.MaxEventDuration)
		}
		return err
	}, nil)
	return windows, err
}

func (s season) applies(game, mode string, at time.Time, maxDuration time.Duration) bool {
	r := s.Event.Rules
	return s.active(at, maxDuration) && (r.FeaturedGame == "" || (r.FeaturedGame == game && r.FeaturedMode == mode))
}

func (s *Service) progressGoals(ctx context.Context, event *v1.MatchResultEvent) error {
	r := event.GetResult()
	if r.GetResultId() == "" || !event.GetAt().IsValid() ||
		r.DurationSeconds < int64(matchresult.MinDuration/time.Second) || len(r.Participants) < matchresult.MinParticipants {
		return nil
	}
	sum := sha256.Sum256([]byte(event.ServerId + "\x00" + r.ResultId))
	receipt := hex.EncodeToString(sum[:])
	return s.walk(ctx, eventPrefix, func(key string) error {
		current, err := read[season](ctx, s.db, key)
		if err != nil || current.Event.Progress >= current.Event.Rules.CommunityGoal ||
			!current.applies(r.GameType, r.Mode, event.At.AsTime(), s.config.MaxEventDuration) {
			return err
		}
		return edit(ctx, s.db, key, func(state *season, _ bool) error {
			if state.Event.Progress >= state.Event.Rules.CommunityGoal || state.Receipts[receipt] ||
				!state.applies(r.GameType, r.Mode, event.At.AsTime(), s.config.MaxEventDuration) {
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
		if !current.Started && current.active(now, s.config.MaxEventDuration) || !current.Ended && (!now.Before(current.end(s.config.MaxEventDuration)) || current.canceled(now)) {
			err = edit(ctx, s.db, key, func(state *season, _ bool) error {
				if !state.Started && state.active(now, s.config.MaxEventDuration) {
					state.Started, state.PendingStart = true, true
				}
				if !state.Ended && (!now.Before(state.end(s.config.MaxEventDuration)) || state.canceled(now)) {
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
