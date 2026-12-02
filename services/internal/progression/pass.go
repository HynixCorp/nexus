package progression

import (
	"context"
	"strconv"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	freeTrack    = v1.BattlePassTrack_BATTLE_PASS_TRACK_FREE
	premiumTrack = v1.BattlePassTrack_BATTLE_PASS_TRACK_PREMIUM
)

func passKey(season string, tier int32, track v1.BattlePassTrack) string {
	return stableID("pass", season, strconv.Itoa(int(tier)), strconv.Itoa(int(track)))
}

func passTier(s season, index int) *v1.BattlePassTier {
	rule := s.Tiers[index]
	return &v1.BattlePassTier{Tier: int32(index + 1), RequiredXp: rule.XP,
		FreeReward: rule.Free.proto(), PremiumReward: rule.Premium.proto()}
}

func battleTier(tx transaction, id string, s season, index int) (*v1.BattlePassTier, error) {
	tier := passTier(s, index)
	_, free, err := load[receipt](tx, "receipt", id, passKey(s.ID, tier.Tier, freeTrack))
	if err != nil {
		return nil, err
	}
	_, premium, err := load[receipt](tx, "receipt", id, passKey(s.ID, tier.Tier, premiumTrack))
	if err != nil {
		return nil, err
	}
	tier.FreeClaimed, tier.PremiumClaimed = free, premium
	return tier, nil
}

func (s *Service) GetBattlePass(ctx context.Context, req *connect.Request[v1.GetBattlePassRequest]) (*connect.Response[v1.GetBattlePassResponse], error) {
	who, _ := ctx.Value(callerKey{}).(caller)
	if who.role == "" {
		preview := new(v1.BattlePassProgress)
		err := s.store.read(ctx, func(tx transaction) error {
			active, err := requireSeason(tx, req.Msg.SeasonId, s.now())
			if err != nil {
				return err
			}
			preview.Season = active.proto()
			for index := range active.Tiers {
				preview.Tiers = append(preview.Tiers, passTier(active, index))
			}
			return nil
		})
		return respond(&v1.GetBattlePassResponse{Progress: preview}, err)
	}
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	at, progress := s.now(), new(v1.BattlePassProgress)
	err = s.store.read(ctx, func(tx transaction) error {
		active, err := requireSeason(tx, req.Msg.SeasonId, at)
		if err != nil {
			return err
		}
		progress.Season = active.proto()
		progress.Xp, _, err = load[int64](tx, "pass-xp", id, active.ID)
		if err != nil {
			return err
		}
		for index := range active.Tiers {
			tier, err := battleTier(tx, id, active, index)
			if err != nil {
				return err
			}
			progress.Tiers = append(progress.Tiers, tier)
		}
		return nil
	})
	if err == nil && s.economy != nil {
		progress.PremiumUnlocked, err = s.economy.HasPremiumPass(ctx, id, progress.Season.Id)
	}
	return respond(&v1.GetBattlePassResponse{Progress: progress}, err)
}

func requireSeason(tx transaction, id string, at time.Time) (season, error) {
	if id != "" && !labelPattern.MatchString(id) {
		return season{}, invalid("invalid season_id")
	}
	active, err := findSeason(tx, id, at)
	if err == nil && active.ID == "" {
		err = missing("progression season not found")
	}
	return active, err
}

func (s *Service) ClaimBattlePassReward(ctx context.Context, req *connect.Request[v1.ClaimBattlePassRewardRequest]) (*connect.Response[v1.ClaimBattlePassRewardResponse], error) {
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	msg := req.Msg
	if !labelPattern.MatchString(msg.SeasonId) || msg.Tier < 1 || (msg.Track != freeTrack && msg.Track != premiumTrack) {
		return nil, invalid("a valid season, tier and track are required")
	}
	at, index := s.now(), int(msg.Tier-1)
	var result *v1.BattlePassTier
	var claimed bool
	err = s.store.read(ctx, func(tx transaction) error {
		active, err := requireSeason(tx, msg.SeasonId, at)
		if err != nil {
			return err
		}
		if index >= len(active.Tiers) {
			return missing("battle-pass tier not found")
		}
		result, err = battleTier(tx, id, active, index)
		claimed = (msg.Track == freeTrack && result.GetFreeClaimed()) || (msg.Track == premiumTrack && result.GetPremiumClaimed())
		return err
	})
	if err != nil || claimed {
		return respond(&v1.ClaimBattlePassRewardResponse{Tier: result}, err)
	}
	if s.economy == nil {
		return nil, rpcError(connect.CodeUnavailable, "progression rewards are unavailable")
	}
	if msg.Track == premiumTrack {
		unlocked, err := s.economy.HasPremiumPass(ctx, id, msg.SeasonId)
		if err != nil {
			return nil, err
		}
		if !unlocked {
			return nil, precondition("the premium battle pass is required")
		}
	}
	err = s.store.write(ctx, func(tx transaction) error {
		active, err := requireSeason(tx, msg.SeasonId, at)
		if err != nil {
			return err
		}
		tier := active.Tiers[index]
		xp, _, err := load[int64](tx, "pass-xp", id, active.ID)
		if err != nil {
			return err
		}
		if xp < tier.XP {
			return precondition("battle-pass tier is not reached")
		}
		reward := tier.Free
		if msg.Track == premiumTrack {
			reward = tier.Premium
		}
		if _, err := queueReward(tx, id, passKey(active.ID, msg.Tier, msg.Track), active.Name+" tier "+strconv.Itoa(int(msg.Tier)), reward, at); err != nil {
			return err
		}
		result, err = battleTier(tx, id, active, index)
		return err
	})
	return respond(&v1.ClaimBattlePassRewardResponse{Tier: result}, err)
}
