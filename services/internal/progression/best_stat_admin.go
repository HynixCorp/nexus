package progression

import (
	"context"
	"strconv"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// RemoveBestStatEntry clears one player's score from a configured minimum-stat board.
func (s *Service) RemoveBestStatEntry(ctx context.Context, req *connect.Request[v1.RemoveBestStatEntryRequest]) (*connect.Response[v1.RemoveBestStatEntryResponse], error) {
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
	period := msg.Period
	if period == v1.ProgressionPeriod_PROGRESSION_PERIOD_UNSPECIFIED {
		period = allTime
	}
	key := stableID("remove-best-stat", msg.IdempotencyKey)
	fingerprint := stableID(msg.GameType, msg.StatKey, msg.Mode, strconv.Itoa(int(period)), msg.SeasonId, msg.Reason)
	at := s.now()
	reply := &v1.RemoveBestStatEntryResponse{}
	err = s.store.write(ctx, func(tx transaction) error {
		prior, found, err := checkAudit(tx, id, key, fingerprint)
		if err != nil {
			return err
		}
		if found {
			reply.Removed = prior.BestStatRemoval.Removed
			return nil
		}
		if !s.config.IsBestStat(msg.GameType, msg.StatKey) {
			return invalid("a configured best stat is required")
		}
		b, err := s.boardFor(tx, &v1.GetProgressionLeaderboardRequest{
			Period: period, GameType: msg.GameType, StatKey: msg.StatKey, Mode: msg.Mode, SeasonId: msg.SeasonId,
		}, at)
		if err != nil {
			return err
		}
		reply.Removed, err = tx.deleteScore(b, id)
		if err != nil {
			return err
		}
		return save(tx, "audit", id, key, audit{
			Fingerprint: fingerprint, Actor: admin, Reason: msg.Reason, At: at,
			BestStatRemoval: &bestStatRemoval{Board: b, Removed: reply.Removed},
		})
	})
	return respond(reply, err)
}
