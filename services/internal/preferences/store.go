package preferences

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"slices"
	"sync"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	maxDocumentBytes = 16 << 10
	maxSlots         = 32
	maxNamespaces    = 64
)

var (
	errConflict = errors.New("preference version changed")
	errLimit    = errors.New("preference limit exceeded")
)

type scope struct {
	owner, namespace string
}

type document struct {
	slot    int32
	data    []byte
	version int64
}

func (d document) proto() *v1.PreferenceDocument {
	return &v1.PreferenceDocument{Slot: d.slot, Data: d.data, Version: d.version}
}

// Store holds namespaced, versioned preference documents.
type Store interface {
	list(context.Context, scope) ([]document, error)
	put(context.Context, scope, document) (document, error)
	remove(context.Context, scope, int32, int64) error
}

// MemoryStore is a disposable, concurrency-safe preference store.
type MemoryStore struct {
	mu      sync.Mutex
	rows    map[string]map[string]map[int32]document
	version int64
}

// NewMemoryStore creates an empty preference store.
func NewMemoryStore() *MemoryStore {
	return &MemoryStore{rows: make(map[string]map[string]map[int32]document)}
}

func (s *MemoryStore) list(_ context.Context, target scope) ([]document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows := s.rows[target.owner][target.namespace]
	result := make([]document, 0, len(rows))
	for _, slot := range slices.Sorted(maps.Keys(rows)) {
		row := rows[slot]
		row.data = bytes.Clone(row.data)
		result = append(result, row)
	}
	return result, nil
}

func (s *MemoryStore) put(_ context.Context, target scope, next document) (document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	namespaces := s.rows[target.owner]
	rows := namespaces[target.namespace]
	if rows[next.slot].version != next.version {
		return document{}, errConflict
	}
	if rows == nil {
		if len(namespaces) >= maxNamespaces {
			return document{}, errLimit
		}
		rows = make(map[int32]document)
		if namespaces == nil {
			namespaces = make(map[string]map[int32]document)
			s.rows[target.owner] = namespaces
		}
		namespaces[target.namespace] = rows
	}
	s.version++
	next.version = s.version
	stored := next
	stored.data = bytes.Clone(stored.data)
	rows[next.slot] = stored
	return next, nil
}

func (s *MemoryStore) remove(_ context.Context, target scope, slot int32, expected int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	namespaces := s.rows[target.owner]
	rows := namespaces[target.namespace]
	if rows[slot].version != expected {
		return errConflict
	}
	delete(rows, slot)
	if len(rows) == 0 {
		delete(namespaces, target.namespace)
	}
	if len(namespaces) == 0 {
		delete(s.rows, target.owner)
	}
	return nil
}
