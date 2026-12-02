package tournaments

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

//go:embed migrations/*.sql
var migrations embed.FS

// Store holds tournaments and events. Updates to each document are serialized.
type Store interface {
	staffAudit(context.Context, *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error)
	get(context.Context, string) ([]byte, error)
	list(context.Context, string, string, int) ([]string, error)
	update(context.Context, string, func([]byte) ([]byte, error)) error
	createCup(context.Context, string, cup, Config) error
	cupWork(context.Context, time.Time, string, int) ([]string, error)
	cupRetention(context.Context, time.Time, int) ([]string, error)
}

var errSkipDocument = errors.New("skip document write")

type memoryStore struct {
	mu        sync.Mutex
	documents map[string][]byte
	cups      map[string]cupIndex
	work      map[string]int64
	closed    map[string]int64
}

// NewMemoryStore constructs a disposable store.
func NewMemoryStore() Store {
	return &memoryStore{documents: make(map[string][]byte), cups: make(map[string]cupIndex),
		work: make(map[string]int64), closed: make(map[string]int64)}
}

func (s *memoryStore) get(_ context.Context, key string) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.documents[key]), nil
}

func (s *memoryStore) list(_ context.Context, prefix, after string, limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	keys := make([]string, 0, limit)
	for key := range maps.Keys(s.documents) {
		if prefix == cupPrefix && !s.cups[key].public {
			continue
		}
		if strings.HasPrefix(key, prefix) && key > after {
			keys = append(keys, key)
		}
	}
	slices.Sort(keys)
	return keys[:min(limit, len(keys))], nil
}

func (s *memoryStore) update(_ context.Context, key string, f func([]byte) ([]byte, error)) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next, err := f(s.documents[key])
	if err == nil && next != nil {
		if strings.HasPrefix(key, cupPrefix) {
			var state cup
			if err := json.Unmarshal(next, &state); err != nil {
				return err
			}
			s.indexCup(key, state)
		}
		s.documents[key] = next
	}
	return err
}

type postgresStore struct{ pool *pgxpool.Pool }

// NewPostgresStore applies the tournament schema with its own Goose history.
func NewPostgresStore(ctx context.Context, pool *pgxpool.Pool) (Store, error) {
	files, err := fs.Sub(migrations, "migrations")
	if err != nil {
		return nil, err
	}
	db := stdlib.OpenDBFromPool(pool)
	defer db.Close()
	locker, err := lock.NewPostgresSessionLocker()
	if err != nil {
		return nil, err
	}
	provider, err := goose.NewProvider(goose.DialectPostgres, db, files,
		goose.WithTableName("goose_tournaments_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply tournament migrations: %w", err)
	}
	return &postgresStore{pool}, nil
}

func getDocument(ctx context.Context, db interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}, key string) ([]byte, error) {
	var data []byte
	err := db.QueryRow(ctx, "SELECT body FROM tournament_documents WHERE key = $1", key).Scan(&data)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return data, err
}

func (s *postgresStore) get(ctx context.Context, key string) ([]byte, error) {
	return getDocument(ctx, s.pool, key)
}

func (s *postgresStore) list(ctx context.Context, prefix, after string, limit int) ([]string, error) {
	query := `SELECT key FROM tournament_documents WHERE starts_with(key, $1) AND key COLLATE "C" > $2 ORDER BY key COLLATE "C" LIMIT $3`
	if prefix == cupPrefix {
		query = `SELECT key FROM tournament_documents WHERE starts_with(key, $1) AND body ? 'Tournament' AND key COLLATE "C" > $2 ORDER BY key COLLATE "C" LIMIT $3`
	}
	rows, err := s.pool.Query(ctx, query, prefix, after, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *postgresStore) update(ctx context.Context, key string, f func([]byte) ([]byte, error)) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		// Serialize first insertion too, when there is no row to lock.
		if err := lockDocument(ctx, tx, key); err != nil {
			return err
		}
		data, err := getDocument(ctx, tx, key)
		if err != nil {
			return err
		}
		next, err := f(data)
		if next == nil || err != nil {
			return err
		}
		_, err = tx.Exec(ctx, "INSERT INTO tournament_documents(key,body) VALUES($1,$2) ON CONFLICT(key) DO UPDATE SET body=EXCLUDED.body", key, next)
		return err
	})
}

func lockDocument(ctx context.Context, tx pgx.Tx, key string) error {
	_, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1, 91802043))", key)
	return err
}

func read[T any](ctx context.Context, db Store, key string) (T, error) {
	var value T
	data, err := db.get(ctx, key)
	if err != nil || data == nil {
		return value, err
	}
	return value, json.Unmarshal(data, &value)
}

func edit[T any](ctx context.Context, db Store, key string, f func(*T, bool) error) error {
	return db.update(ctx, key, func(data []byte) ([]byte, error) {
		var value T
		if data != nil {
			if err := json.Unmarshal(data, &value); err != nil {
				return nil, err
			}
		}
		if err := f(&value, data != nil); err != nil {
			if errors.Is(err, errSkipDocument) {
				return nil, nil
			}
			return nil, err
		}
		next, err := json.Marshal(value)
		if string(data) == string(next) {
			return nil, err
		}
		return next, err
	})
}
