package progression

import (
	"cmp"
	"context"
	"encoding/json"
	"maps"
	"slices"
	"sync"
	"time"
)

type scoreKey struct {
	Board  board
	Player string
}

type pendingDelivery struct {
	delivery
	Next time.Time
}

type memoryTx struct {
	docs     map[documentKey]json.RawMessage
	scores   map[scoreKey]scoreChange
	outcomes map[outcomeKey]storedOutcome
	outbox   map[string]pendingDelivery
	revision int64
}

type memoryStore struct {
	mu    sync.RWMutex
	state memoryTx
}

// NewMemoryStore creates a disposable transactional store for local use and tests.
func NewMemoryStore() Store {
	return &memoryStore{state: memoryTx{
		docs: make(map[documentKey]json.RawMessage), scores: make(map[scoreKey]scoreChange),
		outbox: make(map[string]pendingDelivery), outcomes: make(map[outcomeKey]storedOutcome),
	}}
}

func (s *memoryStore) read(ctx context.Context, apply func(transaction) error) error {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	return apply(&s.state)
}

func (s *memoryStore) write(ctx context.Context, apply func(transaction) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	tx := &memoryTx{
		docs: maps.Clone(s.state.docs), scores: maps.Clone(s.state.scores), outcomes: maps.Clone(s.state.outcomes),
		outbox: maps.Clone(s.state.outbox), revision: s.state.revision,
	}
	if err := apply(tx); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	s.state = *tx
	return nil
}

func (m *memoryTx) get(key documentKey) (json.RawMessage, error) { return m.docs[key], nil }
func (m *memoryTx) put(key documentKey, data json.RawMessage) error {
	m.docs[key] = data
	return nil
}

func (m *memoryTx) list(kind, player string) ([]document, error) {
	var result []document
	for key, data := range m.docs {
		if key.Kind == kind && key.Player == player {
			result = append(result, document{key.ID, data})
		}
	}
	slices.SortFunc(result, func(a, b document) int { return cmp.Compare(a.ID, b.ID) })
	return result, nil
}

func (m *memoryTx) reset(player string) error {
	maps.DeleteFunc(m.docs, func(k documentKey, _ json.RawMessage) bool {
		return k.Player == player && k.Kind != "player" && k.Kind != "receipt" && k.Kind != "audit" && k.Kind != "best-stat-flag"
	})
	maps.DeleteFunc(m.scores, func(k scoreKey, _ scoreChange) bool { return k.Player == player })
	m.removeOutcomes(player)
	return nil
}

func (m *memoryTx) deleteScore(b board, player string) (bool, error) {
	key := scoreKey{b, player}
	_, found := m.scores[key]
	delete(m.scores, key)
	return found, nil
}

func (m *memoryTx) changeScores(changes []scoreChange) error {
	for _, update := range changes {
		k := scoreKey{update.Board, update.Player}
		old, exists := m.scores[k]
		switch update.Aggregation {
		case scoreBest:
			if exists && old.Value >= update.Value {
				continue
			}
		case scoreLatest:
			if old.At.After(update.At) {
				continue
			}
		default:
			update.Value = add(old.Value, update.Value)
		}
		m.scores[k] = update
	}
	return nil
}

func (m *memoryTx) ranked(b board, actor string) ([]score, error) {
	var result []score
	for k, value := range m.scores {
		if k.Board != b {
			continue
		}
		profile, found, err := load[player](m, "player", k.Player, "")
		if err != nil {
			return nil, err
		}
		if found && (!profile.Private || k.Player == actor) {
			result = append(result, score{Player: k.Player, Name: profile.Name, Value: value.Value})
		}
	}
	slices.SortFunc(result, func(a, b score) int {
		if result := cmp.Compare(b.Value, a.Value); result != 0 {
			return result
		}
		return cmp.Compare(a.Player, b.Player)
	})
	for i := range result {
		result[i].Rank = int64(i + 1)
	}
	return result, nil
}

func (m *memoryTx) top(b board, limit int) ([]score, error) {
	result, err := m.ranked(b, "")
	return result[:min(limit, len(result))], err
}

func (m *memoryTx) hasScores(b board) (bool, error) {
	for k := range m.scores {
		if k.Board == b {
			return true, nil
		}
	}
	return false, nil
}

func (m *memoryTx) myRank(b board, actor string) (*score, error) {
	result, err := m.ranked(b, actor)
	for _, value := range result {
		if value.Player == actor {
			return &value, nil
		}
	}
	return nil, err
}

func (m *memoryTx) visibilityRevision() (int64, error) { return m.revision, nil }
func (m *memoryTx) changeVisibility() error {
	m.revision++
	return nil
}

func (m *memoryTx) enqueue(d delivery, at time.Time) error {
	if _, exists := m.outbox[d.ID]; !exists {
		m.outbox[d.ID] = pendingDelivery{d, at}
	}
	return nil
}

func (s *memoryStore) pending(ctx context.Context, now time.Time, limit int) ([]delivery, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var due []pendingDelivery
	for _, item := range s.state.outbox {
		if !item.Next.After(now) {
			due = append(due, item)
		}
	}
	slices.SortFunc(due, func(a, b pendingDelivery) int {
		if order := a.Next.Compare(b.Next); order != 0 {
			return order
		}
		return cmp.Compare(a.ID, b.ID)
	})
	result := make([]delivery, 0, min(limit, len(due)))
	for _, item := range due[:cap(result)] {
		result = append(result, item.delivery)
	}
	return result, ctx.Err()
}

func (s *memoryStore) finish(ctx context.Context, id string, retry time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	if item, found := s.state.outbox[id]; found {
		if retry.IsZero() {
			delete(s.state.outbox, id)
		} else {
			item.Next = retry
			s.state.outbox[id] = item
		}
	}
	return nil
}

func compareKey(a, b documentKey) int {
	return cmp.Or(cmp.Compare(a.Player, b.Player), cmp.Compare(a.ID, b.ID))
}

func (m *memoryTx) keys(kind string, after documentKey, limit int) ([]documentKey, error) {
	var keys []documentKey
	for key := range m.docs {
		if key.Kind == kind && compareKey(key, after) > 0 {
			keys = append(keys, key)
		}
	}
	slices.SortFunc(keys, compareKey)
	return keys[:min(len(keys), limit)], nil
}

func (m *memoryTx) getPlayers(kind, id string, players []string) (map[string]rank, error) {
	result := make(map[string]rank)
	for _, player := range players {
		found, exists, err := load[rank](m, kind, player, id)
		if err != nil {
			return nil, err
		}
		if exists {
			result[player] = found
		}
	}
	return result, nil
}
