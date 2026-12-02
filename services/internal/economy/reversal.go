package economy

import (
	"context"
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

type recoveredPurchase struct {
	ID   string
	Gems int64
}

type gemRecovery struct {
	Balance, Debt int64
	Purchases     []recoveredPurchase
}

type recoveryAccounts struct{ players []string }

func (*recoveryAccounts) Error() string { return "gem reversal needs additional recipient accounts" }

// Gifts and payments lock the same account rows in UUID order. If a gift was
// committed before we locked the payer, roll back and try with its recipient.
func (s *Service) transactRecovery(ctx context.Context, players []string, run func(transaction) error) error {
	for {
		err := s.store.transact(ctx, players, run)
		var more *recoveryAccounts
		if !errors.As(err, &more) {
			return err
		}
		players = append(slices.Clone(players), more.players...)
	}
}

type recoverySource struct {
	player, key  string
	since        time.Time
	after        *purchase
	protectRanks bool
}

// reconcileGemLoss adjusts a reversible shortfall. Wallet funds are recovered
// before ordinary purchases and debt. Pack reversals prioritize gem-funded ranks.
func (s *Service) reconcileGemLoss(tx transaction, source recoverySource, recovery *gemRecovery, delta int64, now time.Time) error {
	if delta == 0 {
		return nil
	}
	if delta < 0 {
		return s.restoreGemLoss(tx, source, recovery, -delta, now)
	}
	a := tx.account(source.player)
	remaining := delta
	if source.protectRanks || a.Gems < delta {
		purchases, err := tx.gemPurchases(source.player)
		if err != nil {
			return err
		}
		// A gem-funded rank must not use its own stipends to absorb the
		// pack reversal. Recover such ranks before drawing down the wallet.
		if source.protectRanks {
			slices.SortStableFunc(purchases, func(a, b *purchase) int {
				if (a.RankID != "") == (b.RankID != "") {
					return 0
				}
				if a.RankID != "" {
					return -1
				}
				return 1
			})
		}
		for _, candidate := range purchases {
			if candidate.PurchasedAt.AsTime().Before(source.since) ||
				source.after != nil && comparePurchase(candidate.EconomyPurchase, source.after.EconomyPurchase) >= 0 {
				continue
			}
			needed := remaining
			if !source.protectRanks || candidate.RankID == "" {
				needed -= a.Gems
			}
			if needed <= 0 {
				break
			}
			p, err := tx.purchase(candidate.Id, source.player)
			if err != nil {
				return err
			}
			recovered := min(needed, p.Amount-p.RecoveredGems)
			if recovered <= 0 {
				continue
			}
			if tx.account(p.RecipientUuid) == nil {
				return &recoveryAccounts{players: []string{p.RecipientUuid}}
			}
			recovery.Purchases = append(recovery.Purchases, recoveredPurchase{ID: p.Id, Gems: recovered})
			remaining -= recovered
			if err := s.reconcileVirtualLoss(tx, source, p, recovered, now); err != nil {
				return err
			}
		}
	}
	debit := min(remaining, a.Gems)
	recovery.Balance += debit
	recovery.Debt += remaining - debit
	return s.clawCurrency(tx, source, gems, remaining, now)
}

func (s *Service) restoreGemLoss(tx transaction, source recoverySource, recovery *gemRecovery, amount int64, now time.Time) error {
	debt := min(amount, recovery.Debt)
	recovery.Debt -= debt
	remaining := amount - debt
	if debt > 0 {
		if err := s.restoreCurrency(tx, source, gems, debt, now); err != nil {
			return err
		}
	}
	for remaining > 0 && len(recovery.Purchases) > 0 {
		last := len(recovery.Purchases) - 1
		taken := &recovery.Purchases[last]
		part := min(taken.Gems, remaining)
		p, err := tx.purchase(taken.ID, source.player)
		if err != nil {
			return err
		}
		if p == nil {
			return fmt.Errorf("missing revoked gem purchase %s", taken.ID)
		}
		if tx.account(p.RecipientUuid) == nil {
			return &recoveryAccounts{players: []string{p.RecipientUuid}}
		}
		if err := s.reconcileVirtualLoss(tx, source, p, -part, now); err != nil {
			return err
		}
		remaining -= part
		taken.Gems -= part
		if taken.Gems == 0 {
			recovery.Purchases = recovery.Purchases[:last]
		}
	}
	if remaining == 0 {
		return nil
	}
	// Losses recorded before recovery tracking only debited the wallet or
	// added debt. Returning their untracked portion uses the same credit.
	recovery.Balance -= min(recovery.Balance, remaining)
	return s.restoreCurrency(tx, source, gems, remaining, now)
}

func (s *Service) reconcileVirtualLoss(tx transaction, source recoverySource, p *purchase, delta int64, now time.Time) error {
	wasReversed := p.Reversed
	p.RecoveredGems += delta
	p.Reversed = p.RecoveredGems > 0
	if wasReversed == p.Reversed {
		return tx.savePurchase(p)
	}
	a := tx.account(p.RecipientUuid)
	if p.Reversed {
		p.RevokedItems = removeItemSource(a, p.Id)
		delete(a.Entitlements, p.Id)
	} else {
		restoreItemSource(a, p.Id, p.RevokedItems, p.PurchasedAt.AsTime())
		p.RevokedItems = nil
		if p.RankID != "" || p.SeasonID != "" {
			a.Entitlements[p.Id] = entitlement{RankID: p.RankID, SeasonID: p.SeasonID}
		}
	}
	if p.RankID != "" || p.SeasonID != "" {
		if err := s.changeEntitlements(tx, p.RecipientUuid, now); err != nil {
			return err
		}
	} else if err := tx.emit(LoadoutSubject, p.RecipientUuid); err != nil {
		return err
	}
	action := "Restore"
	if p.Reversed {
		action = "Revoke"
	}
	if err := tx.journal(journalEntry{
		Player: p.RecipientUuid, Key: source.key, Actor: "economy",
		Reason: fmt.Sprintf("%s %s from purchase %s by %s", action, p.ProductId, p.Id, p.PlayerUuid), At: now,
	}); err != nil {
		return err
	}
	// Save before following rewards so a dependent reversal always sees the
	// current state. A rank's stipend can only have funded later purchases.
	if err := tx.savePurchase(p); err != nil {
		return err
	}
	if err := s.reconcilePremiumRewards(tx, p, now); err != nil {
		return err
	}
	if p.RankID != "" {
		stipend, err := gemStipends(tx, p)
		if err != nil {
			return err
		}
		if !p.Reversed {
			stipend = -stipend
		}
		if err := s.reconcileGemLoss(tx, recoverySource{
			player: p.PlayerUuid, key: "stipend-reversal:" + p.Id, after: p,
		}, &p.GemRecovery, stipend, now); err != nil {
			return err
		}
	}
	return tx.savePurchase(p)
}

func gemStipends(tx transaction, p *purchase) (int64, error) {
	entries, err := tx.rewardEntries(p.PlayerUuid, "stipend:")
	if err != nil {
		return 0, err
	}
	var total int64
	for _, e := range entries {
		if strings.HasSuffix(e.Key, ":"+p.Id) {
			total += e.Gems + repaidDebt(e.Reason, "gem")
		}
	}
	return total, nil
}

func removeItemSource(a *account, source string) map[string]string {
	items := make(map[string]string)
	for id, h := range a.Items {
		if _, ok := h.Sources[source]; !ok {
			continue
		}
		items[id] = h.Slot
		delete(h.Sources, source)
		if len(h.Sources) == 0 {
			removeItem(a, id)
		}
	}
	return items
}

func restoreItemSource(a *account, source string, items map[string]string, at time.Time) {
	for id, slot := range items {
		h := a.Items[id]
		if h.Sources == nil {
			h = holding{Slot: slot, Sources: make(map[string]time.Time)}
		}
		h.Sources[source] = at
		a.Items[id] = h
	}
}

func (s *Service) clawCurrency(tx transaction, source recoverySource, currency v1.EconomyCurrency, amount int64, now time.Time) error {
	if amount == 0 {
		return nil
	}
	a := tx.account(source.player)
	balance, debt, label := a.Gems, &a.GemDebt, "gems"
	if currency == coins {
		balance, debt, label = a.Coins, &a.CoinDebt, "coins"
	}
	debit := min(balance, amount)
	shortfall := amount - debit
	if shortfall > math.MaxInt64-*debt {
		return errLimit
	}
	*debt += shortfall
	entry := journalEntry{
		Player: source.player, Key: source.key, Actor: "economy", Reason: "Reverse " + label, At: now,
	}
	if shortfall > 0 {
		entry.Reason = fmt.Sprintf("Reverse %s, %d outstanding for review", label, shortfall)
	}
	if currency == coins {
		entry.Coins = -debit
	} else {
		entry.Gems = -debit
	}
	if err := s.changeBalance(tx, entry); err != nil {
		return err
	}
	if debit == 0 {
		return tx.emit(WalletSubject, source.player)
	}
	return nil
}

func (s *Service) restoreCurrency(tx transaction, source recoverySource, currency v1.EconomyCurrency, amount int64, now time.Time) error {
	entry := journalEntry{Player: source.player, Key: source.key, Actor: "economy", Reason: "Restore reversed currency", At: now}
	if currency == coins {
		entry.Coins = amount
	} else {
		entry.Gems = amount
	}
	return s.changeBalance(tx, entry)
}
