package growth

import (
	"context"
	"encoding/json"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"
)

// MemoryStore retains growth state for a single development process.
type MemoryStore struct {
	mu sync.Mutex
	memoryTx
}

// NewMemoryStore returns an empty development store.
func NewMemoryStore() *MemoryStore {
	return &MemoryStore{memoryTx: memoryTx{
		values: make(map[string]json.RawMessage), jobs: make(map[string]job), events: make(map[string]event),
	}}
}

type memoryTx struct {
	values map[string]json.RawMessage
	jobs   map[string]job
	events map[string]event
}

func (s *MemoryStore) update(ctx context.Context, _ string, fn func(transaction) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	tx := memoryTx{maps.Clone(s.values), maps.Clone(s.jobs), maps.Clone(s.events)}
	if err := fn(tx); err != nil {
		return err
	}
	s.memoryTx = tx
	return nil
}

func (tx memoryTx) get(key string, value any) (bool, error) {
	data, found := tx.values[key]
	if !found {
		return false, nil
	}
	return true, json.Unmarshal(data, value)
}

func (tx memoryTx) put(key string, value any) error {
	data, err := json.Marshal(value)
	if err == nil {
		tx.values[key] = data
	}
	return err
}

func (tx memoryTx) remove(key string) error {
	delete(tx.values, key)
	return nil
}

func (tx memoryTx) enqueue(j job) error {
	if _, exists := tx.jobs[j.ID]; !exists {
		tx.jobs[j.ID] = j
	}
	return nil
}

func (tx memoryTx) pending(id string) (bool, error) {
	_, exists := tx.jobs[id]
	return exists, nil
}

func (tx memoryTx) record(e event) error {
	if _, exists := tx.events[e.ID]; !exists {
		tx.events[e.ID] = e
	}
	return nil
}

func (s *MemoryStore) keys(_ context.Context, prefix, after string, limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var keys []string
	for key := range s.values {
		if key > after && strings.HasPrefix(key, prefix) {
			keys = append(keys, key)
		}
	}
	slices.Sort(keys)
	return keys[:min(limit, len(keys))], nil
}

func (s *MemoryStore) take(_ context.Context, now time.Time) (*job, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var next job
	for _, j := range s.jobs {
		if !j.Due.After(now) && (next.ID == "" || j.Due.Before(next.Due) || j.Due.Equal(next.Due) && j.ID < next.ID) {
			next = j
		}
	}
	if next.ID == "" {
		return nil, nil
	}
	next.Attempts++
	next.Due = now.Add(30 * time.Second)
	s.jobs[next.ID] = next
	return &next, nil
}

func (s *MemoryStore) finish(_ context.Context, j job, retry time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if current := s.jobs[j.ID]; current.Attempts == j.Attempts {
		if retry.IsZero() {
			delete(s.jobs, j.ID)
		} else {
			current.Due = retry
			s.jobs[j.ID] = current
		}
	}
	return nil
}
