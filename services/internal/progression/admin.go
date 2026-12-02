package progression

import (
	"context"
	"strconv"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func (s *Service) StartProgressionSeason(ctx context.Context, req *connect.Request[v1.StartProgressionSeasonRequest]) (*connect.Response[v1.StartProgressionSeasonResponse], error) {
	if _, err := administrator(ctx); err != nil {
		return nil, err
	}
	spec := req.Msg.Season
	if !labelPattern.MatchString(spec.GetId()) || strings.TrimSpace(spec.GetDisplayName()) == "" ||
		len(spec.DisplayName) > 100 || strings.ContainsRune(spec.DisplayName, 0) ||
		(spec.GetStartsAt() != nil && !spec.GetStartsAt().IsValid()) || !spec.GetEndsAt().IsValid() {
		return nil, invalid("season requires an ID, display name and end time")
	}
	at := s.now()
	start := at
	if spec.StartsAt != nil {
		start = spec.StartsAt.AsTime()
	}
	active := season{ID: spec.Id, Name: strings.TrimSpace(spec.DisplayName),
		Start: start, End: spec.EndsAt.AsTime(), Tiers: s.config.Pass}
	err := s.store.write(ctx, func(tx transaction) error {
		seasons, err := loadAll[season](tx, "season", "")
		if err != nil {
			return err
		}
		for _, previous := range seasons {
			if previous.ID == active.ID {
				if previous.Name == active.Name && (spec.StartsAt == nil || previous.Start.Equal(active.Start)) && previous.End.Equal(active.End) {
					active = previous
					return nil
				}
				return rpcError(connect.CodeAlreadyExists, "season ID has already been used")
			}
			if previous.Start.Before(previous.End) && active.Start.Before(previous.End) && previous.Start.Before(active.End) {
				return precondition("season overlaps existing schedule")
			}
		}
		if !active.Start.Before(active.End) {
			return invalid("season start must precede end")
		}
		if active.Start.Before(at.Truncate(time.Second)) {
			return invalid("season start cannot be in the past")
		}
		return save(tx, "season", "", active.ID, active)
	})
	return respond(&v1.StartProgressionSeasonResponse{Season: active.proto()}, err)
}

func (s *Service) EndProgressionSeason(ctx context.Context, req *connect.Request[v1.EndProgressionSeasonRequest]) (*connect.Response[v1.EndProgressionSeasonResponse], error) {
	if _, err := administrator(ctx); err != nil {
		return nil, err
	}
	if !labelPattern.MatchString(req.Msg.SeasonId) {
		return nil, invalid("invalid season_id")
	}
	at := s.now()
	var result season
	err := s.store.write(ctx, func(tx transaction) error {
		var err error
		result, err = requireSeason(tx, req.Msg.SeasonId, at)
		if err != nil || !result.End.After(at) {
			return err
		}
		result.End = at
		if at.Before(result.Start) {
			result.End = result.Start
		}
		return save(tx, "season", "", result.ID, result)
	})
	return respond(&v1.EndProgressionSeasonResponse{Season: result.proto()}, err)
}

func validAudit(key, reason string) bool {
	return len(key) >= 1 && len(key) <= 128 && !strings.ContainsRune(key, 0) &&
		strings.TrimSpace(reason) != "" && len(reason) <= 512 && !strings.ContainsRune(reason, 0)
}

func (s *Service) GrantProgressionXp(ctx context.Context, req *connect.Request[v1.GrantProgressionXpRequest]) (*connect.Response[v1.GrantProgressionXpResponse], error) {
	admin, err := administrator(ctx)
	if err != nil {
		return nil, err
	}
	msg := req.Msg
	id, err := playerID(msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if msg.Xp <= 0 || msg.Xp > 1e9 || !validAudit(msg.IdempotencyKey, msg.Reason) {
		return nil, invalid("positive XP, reason and idempotency key are required")
	}
	at := s.now()
	key := stableID("grant-xp", msg.IdempotencyKey)
	fingerprint := stableID(strconv.FormatInt(msg.Xp, 10), msg.Reason)
	var result *v1.ProgressionLevel
	err = s.store.write(ctx, func(tx transaction) error {
		prior, found, err := checkAudit(tx, id, key, fingerprint)
		if err != nil || found {
			result = prior.Level
			return err
		}
		p, _, err := load[player](tx, "player", id, "")
		if err != nil {
			return err
		}
		active, err := seasonAt(tx, at)
		if err != nil {
			return err
		}
		scores, err := s.awardXP(tx, id, &p, msg.Xp, active, at, "admin:"+key, nil)
		if err != nil {
			return err
		}
		if err := save(tx, "player", id, "", p); err != nil {
			return err
		}
		if err := tx.changeScores(scores); err != nil {
			return err
		}
		result = s.config.levelFor(p.XP)
		return save(tx, "audit", id, key, audit{Fingerprint: fingerprint, Actor: admin, Reason: msg.Reason, At: at, Level: result})
	})
	return respond(&v1.GrantProgressionXpResponse{Level: result}, err)
}

func (s *Service) ResetProgression(ctx context.Context, req *connect.Request[v1.ResetProgressionRequest]) (*connect.Response[v1.ResetProgressionResponse], error) {
	admin, err := administrator(ctx)
	if err != nil {
		return nil, err
	}
	msg := req.Msg
	id, err := playerID(msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if !validAudit(msg.IdempotencyKey, msg.Reason) {
		return nil, invalid("reason and idempotency key are required")
	}
	at := s.now()
	key := stableID("reset", msg.IdempotencyKey)
	fingerprint := stableID(msg.Reason)
	err = s.store.write(ctx, func(tx transaction) error {
		if _, found, err := checkAudit(tx, id, key, fingerprint); err != nil || found {
			return err
		}
		p, _, err := load[player](tx, "player", id, "")
		if err != nil {
			return err
		}
		p.XP, p.ResetAt = 0, at
		if err := tx.reset(id); err != nil {
			return err
		}
		if err := save(tx, "player", id, "", p); err != nil {
			return err
		}
		if err := tx.changeVisibility(); err != nil {
			return err
		}
		return save(tx, "audit", id, key, audit{Fingerprint: fingerprint, Actor: admin, Reason: msg.Reason, At: at})
	})
	return respond(&v1.ResetProgressionResponse{}, err)
}

func checkAudit(tx transaction, id, key, fingerprint string) (audit, bool, error) {
	prior, found, err := load[audit](tx, "audit", id, key)
	if err == nil && found && prior.Fingerprint != fingerprint {
		err = rpcError(connect.CodeAlreadyExists, "idempotency key was used for another operation")
	}
	return prior, found, err
}
