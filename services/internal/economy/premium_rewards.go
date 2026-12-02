package economy

import (
	"maps"
	"slices"
	"strconv"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const progressionGrant = "grant:progression:"

type premiumReward struct {
	Season      string
	Items       map[string]string
	Coins, Gems int64
	ClaimedAt   time.Time
	Granted     bool
	GemRecovery gemRecovery
}

func premiumReceipt(key, reason, season string) bool {
	// Progression's historical outbox used the same receipt hash for all
	// deliveries and included the tier in the reason, even before clawbacks.
	const marker = " tier "
	index := strings.LastIndex(reason, marker)
	if index < 0 {
		return false
	}
	tier, _, _ := strings.Cut(reason[index+len(marker):], " (")
	number, err := strconv.ParseInt(tier, 10, 32)
	if err != nil || number < 1 {
		return false
	}
	track := strconv.Itoa(int(v1.BattlePassTrack_BATTLE_PASS_TRACK_PREMIUM))
	expected, _ := fingerprint([]string{"pass", season, tier, track})
	return key == expected
}

func (s *Service) premiumRewardSeason(a *account, req GrantRequest) string {
	if req.Source != "progression" {
		return ""
	}
	for season := range a.PassSeasons {
		if premiumReceipt(req.IdempotencyKey, req.Reason, season) {
			return season
		}
	}
	for _, grant := range a.Entitlements {
		if grant.SeasonID != "" && premiumReceipt(req.IdempotencyKey, req.Reason, grant.SeasonID) {
			return grant.SeasonID
		}
	}
	for _, p := range s.config.products {
		if p.Kind == pass && premiumReceipt(req.IdempotencyKey, req.Reason, p.SeasonId) {
			return p.SeasonId
		}
	}
	return ""
}

func hasSeason(a *account, season string, now time.Time) bool {
	for _, grant := range a.Entitlements {
		if grant.SeasonID == season && active(grant, now) {
			return true
		}
	}
	return false
}

func (s *Service) registerPremiumReward(tx transaction, a *account, season string, req GrantRequest, key string, now time.Time) error {
	reward := premiumReward{
		Season: season, Coins: req.Coins, Gems: req.Gems, ClaimedAt: now, Granted: hasSeason(a, season, now),
		Items: make(map[string]string, len(req.ItemIDs)),
	}
	for _, id := range req.ItemIDs {
		reward.Items[id] = s.config.byID[id].Slot
	}
	a.PremiumRewards[key] = reward
	if !reward.Granted {
		return nil
	}
	restoreItemSource(a, key, reward.Items, now)
	if len(reward.Items) > 0 {
		if err := tx.emit(LoadoutSubject, req.PlayerUUID); err != nil {
			return err
		}
	}
	return s.changeBalance(tx, journalEntry{
		Player: req.PlayerUUID, Key: key, Actor: req.Source, Reason: req.Reason, Coins: req.Coins, Gems: req.Gems, At: now,
	})
}

func (s *Service) reconcilePremiumRewards(tx transaction, p *purchase, now time.Time) error {
	if p.SeasonID == "" {
		return nil
	}
	a := tx.account(p.RecipientUuid)
	if !a.PassSeasons[p.SeasonID] {
		if err := importPremiumRewards(tx, a, p.RecipientUuid, p.SeasonID); err != nil {
			return err
		}
		a.PassSeasons[p.SeasonID] = true
	}
	unlocked := hasSeason(a, p.SeasonID, now)
	var after *purchase
	if p.Currency != v1.EconomyCurrency_ECONOMY_CURRENCY_UNSPECIFIED {
		after = p
	}
	for _, key := range slices.Sorted(maps.Keys(a.PremiumRewards)) {
		reward := a.PremiumRewards[key]
		if reward.Season != p.SeasonID || reward.Granted == unlocked {
			continue
		}
		source := recoverySource{player: p.RecipientUuid, key: "pass-reversal:" + key, since: reward.ClaimedAt, after: after}
		reward.Granted = unlocked
		if !unlocked {
			reward.Items = removeItemSource(a, key)
		} else {
			restoreItemSource(a, key, reward.Items, reward.ClaimedAt)
		}
		// Write the state before processing gem-funded downstream purchases.
		a.PremiumRewards[key] = reward
		switch {
		case !unlocked:
			if err := s.clawCurrency(tx, source, coins, reward.Coins, now); err != nil {
				return err
			}
			if err := s.reconcileGemLoss(tx, source, &reward.GemRecovery, reward.Gems, now); err != nil {
				return err
			}
		default:
			if reward.Coins > 0 {
				if err := s.restoreCurrency(tx, source, coins, reward.Coins, now); err != nil {
					return err
				}
			}
			if err := s.reconcileGemLoss(tx, source, &reward.GemRecovery, -reward.Gems, now); err != nil {
				return err
			}
		}
		a.PremiumRewards[key] = reward
		if len(reward.Items) > 0 {
			if err := tx.journal(journalEntry{Player: p.RecipientUuid, Key: source.key, Actor: "economy", Reason: "Reconcile premium reward items", At: now}); err != nil {
				return err
			}
			if err := tx.emit(LoadoutSubject, p.RecipientUuid); err != nil {
				return err
			}
		}
	}
	return nil
}

func importPremiumRewards(tx transaction, a *account, player, season string) error {
	entries, err := tx.rewardEntries(player, progressionGrant)
	if err != nil {
		return err
	}
	for _, e := range entries {
		if _, known := a.PremiumRewards[e.Key]; known || !premiumReceipt(strings.TrimPrefix(e.Key, progressionGrant), e.Reason, season) {
			continue
		}
		reward := premiumReward{
			Season: season, ClaimedAt: e.At, Granted: true, Items: make(map[string]string),
			Coins: e.Coins + repaidDebt(e.Reason, "coin"), Gems: e.Gems + repaidDebt(e.Reason, "gem"),
		}
		for id, holding := range a.Items {
			if _, ok := holding.Sources[e.Key]; ok {
				reward.Items[id] = holding.Slot
			}
		}
		a.PremiumRewards[e.Key] = reward
	}
	return nil
}

func repaidDebt(reason, currency string) int64 {
	_, raw, found := strings.Cut(reason, " ("+currency+" debt repayment: ")
	if !found {
		return 0
	}
	raw, _, _ = strings.Cut(raw, ")")
	value, _ := strconv.ParseInt(raw, 10, 64)
	return value
}
