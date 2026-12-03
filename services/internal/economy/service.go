// Package economy manages the Nexus virtual currencies, store and cosmetic ownership.
package economy

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	// WalletSubject identifies an invalidated wallet.
	WalletSubject = "nexus.economy.wallet"
	// LoadoutSubject identifies invalidated cosmetic state, including ownership.
	LoadoutSubject = "nexus.economy.loadout"
	// EntitlementSubject identifies invalidated supporter or season access.
	EntitlementSubject = "nexus.economy.entitlement"
)

var (
	errInvalid      = errors.New("invalid economy request")
	errMissing      = errors.New("unknown economy product or creator code")
	errConflict     = errors.New("idempotency key was already used for a different request")
	errUnavailable  = errors.New("product or payment method is unavailable")
	errAlreadyOwned = errors.New("all of the product's contents are already owned")
	errStaleQuote   = errors.New("catalog product has changed since confirmation")
	errRequirements = errors.New("player does not meet the product requirements")
	errFunds        = errors.New("balance cannot cover this debit")
	errLimit        = errors.New("wallet limit exceeded")
	errDisabled     = errors.New("Stripe Checkout is unavailable")
	keyPattern      = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9:_./-]{0,159}$`)
)

// GrantRequest is an atomic grant from another service. Source namespaces
// idempotency keys, such as progression.quest and growth.vote.
type GrantRequest struct {
	PlayerUUID, Source, IdempotencyKey, Reason string
	Coins, Gems                                int64
	ItemIDs                                    []string
}

// Granter is the in-process economy interface for reward producers.
type Granter interface {
	Grant(context.Context, GrantRequest) error
}

// Service implements the economy use cases independently of the RPC transport.
type Service struct {
	config          Config
	store           Store
	now             func() time.Time
	checkout        CheckoutProvider
	seasonalCatalog func(context.Context, time.Time) (map[string]bool, error)
}

// NewService creates an economy service using the same rules with either store.
func NewService(config Config, store Store) *Service {
	return &Service{config: config, store: store, now: time.Now}
}

func validUUID(raw string) bool {
	id, err := uuid.Parse(raw)
	return err == nil && id != uuid.Nil && id.String() == raw
}

func normalizeUUID(raw string) string {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return ""
	}
	return id.String()
}

func (s *Service) wallet(player string, a *account) *v1.EconomyWallet {
	return &v1.EconomyWallet{PlayerUuid: player, Coins: a.Coins, Gems: a.Gems, CreatorCode: a.CreatorCode}
}

func (s *Service) supporter(a *account, now time.Time) (string, time.Time) {
	for i := len(s.config.RankOrder) - 1; i >= 0; i-- {
		id := s.config.RankOrder[i]
		var until time.Time
		for _, grant := range a.Entitlements {
			if grant.RankID != id || !active(grant, now) {
				continue
			}
			if grant.Expires.IsZero() {
				return id, time.Time{}
			}
			if grant.Expires.After(until) {
				until = grant.Expires
			}
		}
		if !until.IsZero() {
			return id, until
		}
	}
	return "", time.Time{}
}

func active(e entitlement, now time.Time) bool {
	return e.Expires.IsZero() || e.Expires.After(now)
}

func (s *Service) entitlements(player string, a *account, now time.Time) *v1.EconomyEntitlements {
	id, until := s.supporter(a, now)
	out := &v1.EconomyEntitlements{PlayerUuid: player, Supporter: proto.CloneOf(s.config.ranks[id])}
	if !until.IsZero() {
		out.SupporterExpiresAt = timestamppb.New(until)
	}
	for _, grant := range a.Entitlements {
		if grant.SeasonID != "" && active(grant, now) {
			out.PremiumSeasonIds = append(out.PremiumSeasonIds, grant.SeasonID)
		}
	}
	slices.Sort(out.PremiumSeasonIds)
	out.PremiumSeasonIds = slices.Compact(out.PremiumSeasonIds)
	return out
}

func (s *Service) requirements(a *account, p *v1.EconomyProduct, now time.Time) bool {
	req := p.GetRequirements()
	if required := req.GetSupporterRankId(); required != "" {
		id, _ := s.supporter(a, now)
		if slices.Index(s.config.RankOrder, id) < slices.Index(s.config.RankOrder, required) {
			return false
		}
	}
	for _, id := range req.GetOwnedItemIds() {
		if _, owns := a.Items[id]; !owns {
			return false
		}
	}
	return true
}

func (s *Service) loadout(player string, a *account, now time.Time) *v1.EconomyLoadout {
	out := &v1.EconomyLoadout{PlayerUuid: player, Equipped: make(map[string]string)}
	for slot, id := range a.Equipped {
		if p := s.config.byID[id]; p.GetSlot() == slot && s.requirements(a, p, now) {
			if _, owns := a.Items[id]; owns {
				out.Equipped[slot] = id
			}
		}
	}
	return out
}

func addItem(a *account, item *v1.EconomyProduct, source string, now time.Time) {
	id := item.Id
	h := a.Items[id]
	if h.Sources == nil {
		h = holding{Slot: item.Slot, Sources: make(map[string]time.Time)}
	}
	h.Sources[source] = now
	a.Items[id] = h
}

func removeItem(a *account, id string) {
	h := a.Items[id]
	delete(a.Items, id)
	if a.Equipped[h.Slot] == id {
		delete(a.Equipped, h.Slot)
	}
}

func (s *Service) changeBalance(tx transaction, e journalEntry) error {
	a := tx.account(e.Player)
	if e.Coins < -a.Coins || e.Gems < -a.Gems {
		return errFunds
	}
	coinPaid := min(max(e.Coins, 0), a.CoinDebt)
	gemPaid := min(max(e.Gems, 0), a.GemDebt)
	e.Coins -= coinPaid
	e.Gems -= gemPaid
	if e.Coins > math.MaxInt64-a.Coins || e.Gems > math.MaxInt64-a.Gems {
		return errLimit
	}
	a.CoinDebt -= coinPaid
	a.GemDebt -= gemPaid
	if coinPaid > 0 {
		e.Reason += " (coin debt repayment: " + strconv.FormatInt(coinPaid, 10) + ")"
	}
	if gemPaid > 0 {
		e.Reason += " (gem debt repayment: " + strconv.FormatInt(gemPaid, 10) + ")"
	}
	a.Coins += e.Coins
	a.Gems += e.Gems
	if err := tx.journal(e); err != nil {
		return err
	}
	if e.Coins != 0 || e.Gems != 0 || coinPaid != 0 || gemPaid != 0 {
		return tx.emit(WalletSubject, e.Player)
	}
	return nil
}

func fingerprint(value any) (string, error) {
	encoded, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(encoded)
	return hex.EncodeToString(sum[:]), nil
}

func once[T any](tx transaction, player, key string, request any, run func() (T, error)) (T, error) {
	var result T
	hash, err := fingerprint(request)
	if err != nil {
		return result, err
	}
	old, err := tx.operation(player, key)
	if err != nil {
		return result, err
	}
	if old.Fingerprint != "" {
		if old.Fingerprint != hash {
			return result, errConflict
		}
		err := json.Unmarshal(old.Receipt, &result)
		return result, err
	}
	result, err = run()
	if err != nil {
		return result, err
	}
	receipt, err := json.Marshal(result)
	if err != nil {
		return result, err
	}
	return result, tx.saveOperation(player, key, operation{Fingerprint: hash, Receipt: receipt})
}

func (s *Service) changeEntitlements(tx transaction, player string, now time.Time) error {
	a := tx.account(player)
	var due time.Time
	choose := func(at time.Time) {
		if !at.IsZero() && (due.IsZero() || at.Before(due)) {
			due = at
		}
	}
	for source, e := range a.Entitlements {
		if !active(e, now) {
			delete(a.Entitlements, source)
		} else {
			choose(e.Expires)
		}
	}
	for _, grant := range a.Entitlements {
		if grant.Expires.IsZero() && s.config.ranks[grant.RankID].GetMonthlyGems() > 0 {
			choose(firstOfMonth(now).AddDate(0, 1, 0))
		}
	}
	if err := tx.schedule(player, due); err != nil {
		return err
	}
	if err := tx.emit(EntitlementSubject, player); err != nil {
		return err
	}
	return tx.emit(LoadoutSubject, player)
}

func (s *Service) grantLifetimeStipend(tx transaction, player string, now time.Time) error {
	a := tx.account(player)
	var amount int64
	var source string
	for id, grant := range a.Entitlements {
		perk := s.config.ranks[grant.RankID]
		gems := perk.GetMonthlyGems()
		if a.GemDebt > 0 && gems > 0 && grant.Expires.IsZero() {
			p, err := tx.purchase(id, player)
			if err != nil {
				return err
			}
			if p != nil && p.Currency == v1.EconomyCurrency_ECONOMY_CURRENCY_GEMS {
				continue
			}
		}
		if grant.Expires.IsZero() && (gems > amount || gems > 0 && gems == amount && id < source) {
			source, amount = id, gems
		}
	}
	credited, err := s.stipend(tx, player, now, amount, source)
	if err != nil || credited == 0 {
		return err
	}
	p, err := tx.purchase(source, player)
	if err != nil || p == nil || p.RealMoney == nil {
		return err
	}
	p.StipendGems += credited
	return tx.savePurchase(p)
}

func (s *Service) stipend(tx transaction, player string, period time.Time, amount int64, source string) (int64, error) {
	a := tx.account(player)
	if amount == 0 {
		return 0, nil
	}
	month := firstOfMonth(period)
	credited := a.StipendGems
	switch {
	case month.Before(a.StipendMonth):
		// Stripe can deliver a paid invoice after a newer month's invoice.
		// Earlier months are immutable in the wallet cache but present in the journal.
		entries, err := tx.rewardEntries(player, "stipend:"+month.Format("2006-01")+":")
		if err != nil {
			return 0, err
		}
		credited = 0
		for _, e := range entries {
			credited += e.Gems + repaidDebt(e.Reason, "gem")
		}
	case month.After(a.StipendMonth):
		credited = 0
	}
	delta := amount - credited
	if delta <= 0 {
		return 0, nil
	}
	if !month.Before(a.StipendMonth) {
		a.StipendMonth, a.StipendGems = month, amount
	}
	return delta, s.changeBalance(tx, journalEntry{
		Player: player, Key: "stipend:" + month.Format("2006-01") + ":" + source,
		Actor: "economy", Reason: "Monthly supporter stipend", Gems: delta, At: s.now(),
	})
}

func firstOfMonth(t time.Time) time.Time {
	t = t.UTC()
	return time.Date(t.Year(), t.Month(), 1, 0, 0, 0, 0, time.UTC)
}

func validReason(reason string) bool {
	return strings.TrimSpace(reason) != "" && len(reason) <= 512 && !strings.ContainsRune(reason, 0)
}

// HasPremiumPass reports whether a player holds active premium access for a season.
func (s *Service) HasPremiumPass(ctx context.Context, player, season string) (bool, error) {
	if !validUUID(player) || !idPattern.MatchString(season) {
		return false, errInvalid
	}
	a, err := s.store.read(ctx, player)
	if err != nil {
		return false, err
	}
	now := s.now()
	for _, grant := range a.Entitlements {
		if grant.SeasonID == season && active(grant, now) {
			return true, nil
		}
	}
	return false, nil
}

// Grant adds coins, gems and cosmetic items in one transaction.
func (s *Service) Grant(ctx context.Context, req GrantRequest) error {
	if !validUUID(req.PlayerUUID) || !idPattern.MatchString(strings.ReplaceAll(req.Source, ".", "_")) ||
		!keyPattern.MatchString(req.IdempotencyKey) || !validReason(req.Reason) || len(req.ItemIDs) > 100 ||
		req.Coins < 0 || req.Coins > maxAmount || req.Gems < 0 || req.Gems > maxAmount ||
		req.Coins == 0 && req.Gems == 0 && len(req.ItemIDs) == 0 {
		return errInvalid
	}
	ids := slices.Clone(req.ItemIDs)
	slices.Sort(ids)
	req.ItemIDs = slices.Compact(ids)
	return s.store.transact(ctx, []string{req.PlayerUUID}, func(tx transaction) error {
		key := "grant:" + req.Source + ":" + req.IdempotencyKey
		_, err := once(tx, req.PlayerUUID, key, req, func() (struct{}, error) {
			a := tx.account(req.PlayerUUID)
			now := s.now()
			for _, id := range req.ItemIDs {
				p := s.config.byID[id]
				if p.GetKind() != cosmetic {
					return struct{}{}, errMissing
				}
			}
			if season := s.premiumRewardSeason(a, req); season != "" {
				return struct{}{}, s.registerPremiumReward(tx, a, season, req, key, now)
			}
			for _, id := range req.ItemIDs {
				p := s.config.byID[id]
				addItem(a, p, key, now)
			}
			if len(req.ItemIDs) > 0 {
				if err := tx.emit(LoadoutSubject, req.PlayerUUID); err != nil {
					return struct{}{}, err
				}
			}
			return struct{}{}, s.changeBalance(tx, journalEntry{req.PlayerUUID, key, req.Source, req.Reason, req.Coins, req.Gems, now})
		})
		return err
	})
}
