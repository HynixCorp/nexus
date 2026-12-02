package growth

import (
	"context"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

type dailyClaim struct {
	Day       string
	Coins     int64
	Streak    int32
	GraceUsed bool
}

func nextDaily(prev dailyClaim, today time.Time, supporter bool) dailyClaim {
	next := dailyClaim{Day: date(today), Streak: 1}
	switch {
	case prev.Day == date(today.AddDate(0, 0, -1)):
		next.Streak, next.GraceUsed = prev.Streak+1, prev.GraceUsed
	case supporter && !prev.GraceUsed && prev.Day == date(today.AddDate(0, 0, -2)):
		next.Streak, next.GraceUsed = prev.Streak+1, true
	}
	return next
}

func (s *Service) daily(ctx context.Context, player, requested string, claim bool) (*v1.DailyReward, error) {
	if claim {
		if _, err := time.Parse(dateFormat, requested); err != nil {
			return nil, errInvalid
		}
	}
	if claim && s.deps.Granter == nil {
		return nil, errDisabled
	}
	var supporter bool
	if (!claim || requested == date(s.now())) && s.deps.SupporterRank != nil {
		rank, err := s.deps.SupporterRank(ctx, player)
		if err != nil {
			return nil, err
		}
		supporter = rank != ""
	}
	var result *v1.DailyReward
	err := s.db.update(ctx, "daily:"+player, func(tx transaction) error {
		now := s.now()
		today := day(now)
		if !claim {
			requested = date(today)
		}
		key := "daily:" + player + ":" + requested
		receipt, err := read[dailyClaim](tx, key)
		if err != nil {
			return err
		}
		claimed := receipt.Day != ""
		if !claimed {
			if requested != date(today) {
				return errIneligible
			}
			prev, err := read[dailyClaim](tx, "daily:"+player)
			if err != nil {
				return err
			}
			if prev.Day > requested {
				return errIneligible
			}
			receipt = nextDaily(prev, today, supporter)
			receipt.Coins = s.config.DailyCoins[min(int(receipt.Streak), len(s.config.DailyCoins))-1]
		}
		if claim && !claimed {
			if err := s.grant(tx, "daily", key, player, receipt.Coins, now); err != nil {
				return err
			}
			if err := tx.put("daily:"+player, receipt); err != nil {
				return err
			}
			if err := tx.put(key, receipt); err != nil {
				return err
			}
			claimed = true
		}
		pending, err := tx.pending(key)
		result = &v1.DailyReward{Day: receipt.Day, Claimed: claimed, Streak: receipt.Streak, CalendarCoins: slices.Clone(s.config.DailyCoins),
			RewardCoins: receipt.Coins, SupporterGrace: supporter && !receipt.GraceUsed, RewardPending: pending}
		return err
	})
	return result, err
}

// GetDailyReward returns the current UTC day's claim and streak calendar.
func (s *Service) GetDailyReward(ctx context.Context, _ *connect.Request[v1.GetDailyRewardRequest]) (*connect.Response[v1.GetDailyRewardResponse], error) {
	reward, err := s.daily(ctx, actor(ctx), "", false)
	return connect.NewResponse(&v1.GetDailyRewardResponse{Reward: reward}), s.rpcError(ctx, err)
}

// ClaimDailyReward commits exactly one fixed reward per player and UTC day.
func (s *Service) ClaimDailyReward(ctx context.Context, req *connect.Request[v1.ClaimDailyRewardRequest]) (*connect.Response[v1.ClaimDailyRewardResponse], error) {
	reward, err := s.daily(ctx, actor(ctx), req.Msg.Day, true)
	return connect.NewResponse(&v1.ClaimDailyRewardResponse{Reward: reward}), s.rpcError(ctx, err)
}
