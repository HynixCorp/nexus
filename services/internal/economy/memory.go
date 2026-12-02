package economy

import (
	"context"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

type playerKey struct{ player, key string }

// MemoryStore provides the same transaction semantics for local development.
type MemoryStore struct {
	mu           sync.Mutex
	accounts     map[string]*account
	operations   map[playerKey]operation
	earnings     map[playerKey]int64
	matches      map[string]time.Time
	purchases    map[string]*purchase
	attributions []attribution
	ledger       []journalEntry
	outbox       []event
	nextEvent    int64
	expirations  map[string]time.Time
	exceptions   map[playerKey]paymentException
}

// NewMemoryStore returns an empty, process-local economy store.
func NewMemoryStore() *MemoryStore {
	return &MemoryStore{
		accounts: make(map[string]*account), operations: make(map[playerKey]operation),
		earnings: make(map[playerKey]int64), matches: make(map[string]time.Time), purchases: make(map[string]*purchase), expirations: make(map[string]time.Time),
		exceptions: make(map[playerKey]paymentException),
	}
}

type memoryTx struct {
	store *MemoryStore
	*MemoryStore
}

func cloneAccount(prev *account) *account {
	a := new(account)
	if prev != nil {
		*a = *prev
		a.Items = maps.Clone(prev.Items)
		for id, h := range a.Items {
			h.Sources = maps.Clone(h.Sources)
			a.Items[id] = h
		}
		a.Equipped = maps.Clone(prev.Equipped)
		a.Pending = maps.Clone(prev.Pending)
		a.Entitlements = maps.Clone(prev.Entitlements)
		a.PassSeasons = maps.Clone(prev.PassSeasons)
		a.PremiumRewards = maps.Clone(prev.PremiumRewards)
		for key, reward := range a.PremiumRewards {
			reward.GemRecovery.Purchases = slices.Clone(reward.GemRecovery.Purchases)
			a.PremiumRewards[key] = reward
		}
	}
	a.prepare()
	return a
}

func (s *MemoryStore) transact(ctx context.Context, players []string, run func(transaction) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	staged := NewMemoryStore()
	for _, player := range players {
		staged.accounts[player] = cloneAccount(s.accounts[player])
	}
	if err := run(memoryTx{store: s, MemoryStore: staged}); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	maps.Copy(s.accounts, staged.accounts)
	maps.Copy(s.operations, staged.operations)
	maps.Copy(s.earnings, staged.earnings)
	maps.Copy(s.matches, staged.matches)
	maps.Copy(s.purchases, staged.purchases)
	maps.Copy(s.exceptions, staged.exceptions)
	for player, due := range staged.expirations {
		if due.IsZero() {
			delete(s.expirations, player)
		} else {
			s.expirations[player] = due
		}
	}
	s.attributions = append(s.attributions, staged.attributions...)
	s.ledger = append(s.ledger, staged.ledger...)
	for _, e := range staged.outbox {
		s.nextEvent++
		e.ID = s.nextEvent
		s.outbox = append(s.outbox, e)
	}
	return nil
}

func (t memoryTx) account(player string) *account { return t.accounts[player] }

func (t memoryTx) operation(player, key string) (operation, error) {
	k := playerKey{player, key}
	if op, exists := t.operations[k]; exists {
		return op, nil
	}
	return t.store.operations[k], nil
}

func (t memoryTx) saveOperation(player, key string, op operation) error {
	t.operations[playerKey{player, key}] = op
	return nil
}

func (t memoryTx) journal(e journalEntry) error {
	t.ledger = append(t.ledger, e)
	return nil
}

func (t memoryTx) earned(player, day string, delta int64) (int64, error) {
	k := playerKey{player, day}
	total, ok := t.earnings[k]
	if !ok {
		total = t.store.earnings[k]
	}
	total += delta
	t.earnings[k] = total
	return total, nil
}

func (t memoryTx) claimMatch(key string, at time.Time) (bool, error) {
	if !t.store.matches[key].IsZero() || !t.matches[key].IsZero() {
		return false, nil
	}
	t.matches[key] = at
	return true, nil
}

func (t memoryTx) purchase(id, player string) (*purchase, error) {
	prev := t.purchases[id]
	if prev == nil {
		prev = t.store.purchases[id]
	}
	if prev == nil || prev.PlayerUuid != player {
		return nil, nil
	}
	p := *prev
	p.EconomyPurchase = proto.CloneOf(prev.EconomyPurchase)
	p.GemRecovery.Purchases = slices.Clone(prev.GemRecovery.Purchases)
	p.RevokedItems = maps.Clone(prev.RevokedItems)
	return &p, nil
}

func (t memoryTx) gemPurchases(player string) ([]*purchase, error) {
	var out []*purchase
	for id := range t.store.purchases {
		if t.purchases[id] == nil {
			copy, _ := t.purchase(id, player)
			if copy != nil && copy.Currency == gems {
				out = append(out, copy)
			}
		}
	}
	for id, p := range t.purchases {
		if p.PlayerUuid == player && p.Currency == gems {
			copy, _ := t.purchase(id, player)
			out = append(out, copy)
		}
	}
	slices.SortFunc(out, func(a, b *purchase) int { return comparePurchase(a.EconomyPurchase, b.EconomyPurchase) })
	return out, nil
}

func (t memoryTx) rewardEntries(player, keyPrefix string) ([]journalEntry, error) {
	var out []journalEntry
	for _, source := range [][]journalEntry{t.store.ledger, t.ledger} {
		for _, row := range source {
			if row.Player == player && strings.HasPrefix(row.Key, keyPrefix) {
				out = append(out, row)
			}
		}
	}
	return out, nil
}

func (t memoryTx) paymentException(pay Payment, order CheckoutOrder, reason string, at time.Time) (bool, error) {
	key := playerKey{pay.Player, pay.ID}
	_, exists := t.store.exceptions[key]
	t.exceptions[key] = paymentException{Payment: pay, Order: order, Reason: reason, At: at}
	return !exists, nil
}

func (t memoryTx) savePurchase(p *purchase) error {
	t.purchases[p.Id] = p
	return nil
}

func (t memoryTx) attribute(a attribution) error {
	t.attributions = append(t.attributions, a)
	return nil
}

func (t memoryTx) emit(subject, player string) error {
	t.outbox = append(t.outbox, event{Subject: subject, Player: player})
	return nil
}

func (t memoryTx) schedule(player string, due time.Time) error {
	t.expirations[player] = due
	return nil
}

func (s *MemoryStore) read(_ context.Context, player string) (*account, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneAccount(s.accounts[player]), nil
}

func (s *MemoryStore) readSupporters(_ context.Context, players []string) (map[string]*account, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	accounts := make(map[string]*account)
	for _, id := range players {
		if a := s.accounts[id]; a != nil && len(a.Entitlements) > 0 {
			accounts[id] = &account{Entitlements: maps.Clone(a.Entitlements)}
		}
	}
	return accounts, nil
}

func (s *MemoryStore) history(_ context.Context, player, before string, limit int) ([]*v1.EconomyPurchase, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*v1.EconomyPurchase
	for _, p := range s.purchases {
		if p.PlayerUuid == player && (before == "" || s.purchases[before] != nil && s.purchases[before].PlayerUuid == player && comparePurchase(p.EconomyPurchase, s.purchases[before].EconomyPurchase) > 0) {
			out = append(out, proto.CloneOf(p.EconomyPurchase))
		}
	}
	slices.SortFunc(out, comparePurchase)
	return out[:min(len(out), limit)], nil
}

func comparePurchase(a, b *v1.EconomyPurchase) int {
	if date := b.PurchasedAt.AsTime().Compare(a.PurchasedAt.AsTime()); date != 0 {
		return date
	}
	return strings.Compare(b.Id, a.Id)
}

func (s *MemoryStore) payouts(_ context.Context, from, until time.Time, code string) ([]*v1.CreatorPayout, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	totals := make(map[playerKey]*v1.CreatorPayout)
	for _, row := range s.attributions {
		if row.At.Before(from) || !row.At.Before(until) || code != "" && row.Code != code {
			continue
		}
		key := playerKey{row.Code, row.Currency}
		p := totals[key]
		if p == nil {
			p = &v1.CreatorPayout{CreatorCode: row.Code, Currency: row.Currency}
			totals[key] = p
		}
		p.GrossMinor += row.Gross
		p.RefundedMinor += row.Refunded
		p.PayoutMinor += row.Payout
	}
	out := slices.Collect(maps.Values(totals))
	slices.SortFunc(out, func(a, b *v1.CreatorPayout) int {
		if byCode := strings.Compare(a.CreatorCode, b.CreatorCode); byCode != 0 {
			return byCode
		}
		return strings.Compare(a.Currency, b.Currency)
	})
	return out, nil
}

func (s *MemoryStore) events(context.Context) ([]event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.outbox[:min(len(s.outbox), 64)]), nil
}

func (s *MemoryStore) ack(_ context.Context, id int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.outbox = slices.DeleteFunc(s.outbox, func(e event) bool { return e.ID == id })
	return nil
}

func (s *MemoryStore) expired(_ context.Context, now time.Time) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []string
	for id, due := range s.expirations {
		if !due.After(now) {
			out = append(out, id)
		}
	}
	return out[:min(len(out), 64)], nil
}

func (s *MemoryStore) pruneMatchClaims(ctx context.Context, before time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	maps.DeleteFunc(s.matches, func(_ string, at time.Time) bool { return at.Before(before) })
	return nil
}
