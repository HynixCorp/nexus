package progression

import (
	"context"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
)

type rankedReview struct {
	Match                                                        match
	ServerID, ResultID, Season, Flagged, Actor, Decision, Reason string
	ReviewedAt                                                   time.Time
}

// Keep the original UTC day's opponent counts while a result from that queue awaits review.
func pinReviewDay(tx transaction, m match, change int) error {
	key := m.Game + ":" + m.Mode
	days, _, err := load[map[string]int](tx, "rank-review-days", "", key)
	if err != nil {
		return err
	}
	if days == nil {
		days = make(map[string]int)
	}
	day, _ := calendar(daily, m.At)
	days[day] += change
	if days[day] <= 0 {
		delete(days, day)
	}
	return save(tx, "rank-review-days", "", key, days)
}

func holdRating(tx transaction, m match, seasonID string, event *v1.MatchResultEvent) error {
	flagged := event.GetResult().GetReviewParticipantUuid()
	if _, ok := m.Participants[flagged]; !ok {
		return errInvalidMatch
	}
	if err := pinReviewDay(tx, m, 1); err != nil {
		return err
	}
	return save(tx, "rank-review", "", m.ID, rankedReview{ServerID: event.ServerId, ResultID: event.Result.ResultId, Match: m, Season: seasonID, Flagged: flagged})
}

// ReviewRankedResult applies only the rating portion of an already credited match.
// The disposition and resulting score changes commit in the same serialized transaction.
func (s *Service) ReviewRankedResult(ctx context.Context, req *connect.Request[v1.ReviewRankedResultRequest]) (*connect.Response[v1.ReviewRankedResultResponse], error) {
	actor, err := rankedReviewer(ctx, roles.Admin)
	if err != nil {
		return nil, err
	}
	r := req.Msg
	if !labelPattern.MatchString(r.ServerId) || r.ResultId == "" || len(r.ResultId) > 160 ||
		(r.Decision != "clear" && r.Decision != "confirm") || strings.TrimSpace(r.Reason) == "" || len(r.Reason) > 512 || strings.ContainsRune(r.Reason, 0) {
		return nil, invalid("server, result, clear or confirm, and a reason are required")
	}
	id := stableID(r.ServerId, r.ResultId)
	who, _ := ctx.Value(callerKey{}).(caller)
	if who.role == "web" {
		// The held roster is immutable. Read roles before opening a write
		// transaction so role lookups can use the same PostgreSQL pool.
		var hold rankedReview
		if err := s.store.read(ctx, func(tx transaction) error {
			var err error
			hold, err = loadRankedReview(tx, id)
			return err
		}); err != nil {
			return nil, err
		}
		if err := authorizeRankedDecision(ctx, who, hold, r.Decision); err != nil {
			return nil, err
		}
	}
	err = s.store.write(ctx, func(tx transaction) error {
		h, err := loadRankedReview(tx, id)
		if err != nil {
			return err
		}
		if h.Decision == r.Decision {
			return nil
		}
		if h.Decision != "" {
			return precondition("review already finalized")
		}
		if r.Decision == "clear" {
			players := make(map[string]player, len(h.Match.Participants))
			for participant := range h.Match.Participants {
				p, _, err := load[player](tx, "player", participant, "")
				if err != nil {
					return err
				}
				if h.Match.At.After(p.ResetAt) {
					players[participant] = p
				}
			}
			scores, err := s.rateMatch(tx, h.Match, season{ID: h.Season}, players, nil)
			if err != nil {
				return err
			}
			if err := changeMatchScores(tx, scores); err != nil {
				return err
			}
		}
		if err := pinReviewDay(tx, h.Match, -1); err != nil {
			return err
		}
		h.Actor, h.Decision, h.Reason, h.ReviewedAt = actor, r.Decision, r.Reason, s.now()
		return save(tx, "rank-review", "", id, h)
	})
	return respond(&v1.ReviewRankedResultResponse{Decision: r.Decision}, err)
}

func loadRankedReview(tx transaction, id string) (rankedReview, error) {
	h, found, err := load[rankedReview](tx, "rank-review", "", id)
	if err == nil && !found {
		err = rpcError(connect.CodeNotFound, "no ranked hold for this result")
	}
	return h, err
}

func authorizeRankedDecision(ctx context.Context, who caller, hold rankedReview, decision string) error {
	if _, played := hold.Match.Participants[who.player]; played || hold.Flagged == who.player {
		return rpcError(connect.CodePermissionDenied, "participants cannot review their own match")
	}
	if decision != "confirm" {
		return nil
	}
	for participant := range hold.Match.Participants {
		held, err := who.readRoles(ctx, participant)
		if err != nil {
			return rpcError(connect.CodeUnavailable, "player roles are unavailable")
		}
		if roles.RankOf(held) >= who.staffRank {
			return rpcError(connect.CodePermissionDenied, "confirming this hold requires a higher staff rank")
		}
	}
	return nil
}
