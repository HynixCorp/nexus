package preferences

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"slices"
	"strings"
	"sync"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	maxDocumentBytes        = 16 << 10
	maxSlots                = 32
	maxNamespaces           = 64
	maxGameNamespaces       = 16
	maxUINamespaces         = 7
	maxUnreservedNamespaces = maxNamespaces - maxUINamespaces - 1
)

var (
	errConflict = errors.New("preference version changed")
	errLimit    = errors.New("preference limit exceeded")
)

type scope struct {
	owner, namespace string
}

const visibilityNamespace = "cosmetics.visibility"

type namespaceRevision struct {
	name    string
	version int64
}

// canCreateNamespace allows new namespaces within their own budget. Existing
// namespaces remain usable even if the player is over a new quota.
func canCreateNamespace(next string, existing []namespaceRevision) bool {
	prefix, _, _ := strings.Cut(next, ".")
	unreserved, ui := 0, 0
	counts := make(map[string]int)
	for _, ns := range existing {
		if ns.name == next {
			return true
		}
		switch {
		case ns.name == visibilityNamespace || ns.name == localeNamespace:
		case strings.HasPrefix(ns.name, "ui."):
			ui++
		default:
			game, _, _ := strings.Cut(ns.name, ".")
			if counts[game] < maxGameNamespaces {
				unreserved++
			}
			counts[game]++
		}
	}
	switch {
	case next == visibilityNamespace || next == localeNamespace:
		return true
	case prefix == "ui":
		return ui < maxUINamespaces-1
	default:
		return unreserved < maxUnreservedNamespaces && counts[prefix] < maxGameNamespaces
	}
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
	namespaces(context.Context, string) ([]namespaceRevision, error)
	clear(context.Context, scope, int64) error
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
		if !canCreateNamespace(target.namespace, revisions(namespaces)) {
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

func revisions(rows map[string]map[int32]document) []namespaceRevision {
	result := make([]namespaceRevision, 0, len(rows))
	for _, name := range slices.Sorted(maps.Keys(rows)) {
		result = append(result, namespaceRevision{name, latestVersion(rows[name])})
	}
	return result
}

func latestVersion(rows map[int32]document) int64 {
	var version int64
	for _, doc := range rows {
		version = max(version, doc.version)
	}
	return version
}

func (s *MemoryStore) namespaces(_ context.Context, owner string) ([]namespaceRevision, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return revisions(s.rows[owner]), nil
}

func (s *MemoryStore) clear(_ context.Context, target scope, version int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	namespaces := s.rows[target.owner]
	latest := latestVersion(namespaces[target.namespace])
	if latest != 0 && latest != version {
		return errConflict
	}
	delete(namespaces, target.namespace)
	if len(namespaces) == 0 {
		delete(s.rows, target.owner)
	}
	return nil
}
