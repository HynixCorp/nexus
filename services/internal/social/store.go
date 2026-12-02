// Package social implements network-wide friendships, parties, guilds and messaging.
package social

import (
	"cmp"
	"context"
	"encoding/json"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

type key struct{ kind, owner, id string }

type record struct {
	key
	value   []byte
	expires time.Time
}

type pendingEvent struct {
	payload []byte
	expires time.Time
}

// Store provides atomic social updates and a durable event outbox.
type Store interface {
	read(context.Context, func(transaction) error) error
	write(context.Context, func(transaction) error) error
	deliver(context.Context, time.Time, func([]byte) error) (bool, error)
	prune(context.Context, time.Time) error
}

type transaction interface {
	get(key) (record, bool, error)
	list(kind, owner string) ([]record, error)
	put(record) error
	remove(key) error
	emit(pendingEvent) error
	topGuilds(int) ([]*v1.SocialGuild, error)
	claimMatch(id string) (bool, error)
}

func load[T any](tx transaction, k key) (T, bool, error) {
	var result T
	r, found, err := tx.get(k)
	if err != nil || !found {
		return result, found, err
	}
	return result, true, json.Unmarshal(r.value, &result)
}

func save(tx transaction, k key, value any, expires time.Time) error {
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return tx.put(record{key: k, value: data, expires: expires})
}

func decodeRecords[T any](rows []record) ([]T, error) {
	items := make([]T, 0, len(rows))
	for _, row := range rows {
		var item T
		if err := json.Unmarshal(row.value, &item); err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, nil
}

func list[T any](tx transaction, kind, owner string) ([]T, error) {
	rows, err := tx.list(kind, owner)
	if err != nil {
		return nil, err
	}
	return decodeRecords[T](rows)
}

func queue(tx transaction, event *v1.SocialEvent, expires time.Time) error {
	payload, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	return tx.emit(pendingEvent{payload, expires})
}

type memoryStore struct {
	mu    sync.Mutex
	state memoryState
}

type memoryState struct {
	rows    map[key]record
	matches map[string]struct{}
	outbox  []pendingEvent
}

// NewMemoryStore creates a disposable social store.
func NewMemoryStore() Store {
	return &memoryStore{state: memoryState{rows: make(map[key]record), matches: make(map[string]struct{})}}
}

func (m *memoryStore) read(ctx context.Context, apply func(transaction) error) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	return apply(&m.state)
}

func (m *memoryStore) write(ctx context.Context, apply func(transaction) error) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	next := memoryState{maps.Clone(m.state.rows), maps.Clone(m.state.matches), slices.Clone(m.state.outbox)}
	if err := apply(&next); err != nil {
		return err
	}
	m.state = next
	return nil
}

func (m *memoryStore) deliver(ctx context.Context, now time.Time, send func([]byte) error) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return false, err
	}
	if len(m.state.outbox) == 0 {
		return false, nil
	}
	event := m.state.outbox[0]
	if event.expires.After(now) {
		if err := send(event.payload); err != nil {
			return false, err
		}
	}
	m.state.outbox = slices.Delete(m.state.outbox, 0, 1)
	return true, nil
}

func (m *memoryStore) prune(ctx context.Context, now time.Time) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	for k, value := range m.state.rows {
		if !value.expires.IsZero() && !value.expires.After(now) {
			delete(m.state.rows, k)
		}
	}
	return nil
}

func (m *memoryState) get(k key) (record, bool, error) {
	r, ok := m.rows[k]
	return r, ok, nil
}

func (m *memoryState) list(kind, owner string) ([]record, error) {
	var result []record
	for k, r := range m.rows {
		if k.kind == kind && (owner == "" || k.owner == owner) {
			result = append(result, r)
		}
	}
	slices.SortFunc(result, func(a, b record) int {
		if order := strings.Compare(a.owner, b.owner); order != 0 {
			return order
		}
		return strings.Compare(a.id, b.id)
	})
	return result, nil
}

func (m *memoryState) put(r record) error {
	m.rows[r.key] = r
	return nil
}

func (m *memoryState) remove(k key) error {
	delete(m.rows, k)
	return nil
}

func (m *memoryState) emit(event pendingEvent) error {
	m.outbox = append(m.outbox, event)
	return nil
}

func (m *memoryState) claimMatch(id string) (bool, error) {
	_, found := m.matches[id]
	m.matches[id] = struct{}{}
	return !found, nil
}

func (m *memoryState) topGuilds(limit int) ([]*v1.SocialGuild, error) {
	guilds, err := list[*v1.SocialGuild](m, "guild", "")
	if err != nil {
		return nil, err
	}
	slices.SortFunc(guilds, func(a, b *v1.SocialGuild) int {
		if rank := cmp.Compare(b.Xp, a.Xp); rank != 0 {
			return rank
		}
		return strings.Compare(a.Id, b.Id)
	})
	return guilds[:min(len(guilds), limit)], nil
}
