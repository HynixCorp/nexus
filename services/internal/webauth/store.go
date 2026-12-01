package webauth

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// ChallengeStore persists short-lived proofs and rate limits across requests.
// Take must atomically delete the value, returning nil for missing or expired
// proofs. Put returns false on collision. Keys do not contain raw credentials.
type ChallengeStore interface {
	Put(ctx context.Context, key string, value []byte, now, expires time.Time) (bool, error)
	Take(ctx context.Context, key string, now time.Time) ([]byte, error)
	AllowToken(ctx context.Context, key string, now time.Time, interval time.Duration, burst int) (bool, error)
	Allow(ctx context.Context, key string, now time.Time, window time.Duration, limit int) (bool, error)
}

type challenge struct {
	value   []byte
	expires time.Time
	count   int
}

// MemoryStore is a single-process challenge store for development and tests.
type MemoryStore struct {
	mu      sync.Mutex
	values  map[string]challenge
	pruneAt time.Time
}

// NewMemoryStore returns an empty challenge store.
func NewMemoryStore() *MemoryStore { return &MemoryStore{values: make(map[string]challenge)} }

// Put inserts a proof if there is no live proof at key.
func (s *MemoryStore) Put(_ context.Context, key string, value []byte, now, expires time.Time) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(now)
	if s.values[key].expires.After(now) {
		return false, nil
	}
	s.values[key] = challenge{value: value, expires: expires}
	return true, nil
}

// Take consumes a proof even when it has expired.
func (s *MemoryStore) Take(_ context.Context, key string, now time.Time) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	record := s.values[key]
	delete(s.values, key)
	if !record.expires.After(now) {
		return nil, nil
	}
	return record.value, nil
}

// Allow reports whether another request fits in the current time window.
func (s *MemoryStore) Allow(_ context.Context, key string, now time.Time, window time.Duration, limit int) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(now)
	record := s.values[key]
	if !record.expires.After(now) {
		record = challenge{expires: now.Add(window)}
	}
	if record.count >= limit {
		return false, nil
	}
	record.count++
	s.values[key] = record
	return true, nil
}

// AllowToken advances the time at which a client bucket will be full by one token interval.
func (s *MemoryStore) AllowToken(_ context.Context, key string, now time.Time, interval time.Duration, burst int) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(now)
	full := s.values[key].expires
	if full.Before(now) {
		full = now
	}
	full = full.Add(interval)
	if full.After(now.Add(time.Duration(burst) * interval)) {
		return false, nil
	}
	s.values[key] = challenge{expires: full}
	return true, nil
}

func (s *MemoryStore) prune(now time.Time) {
	if now.Before(s.pruneAt) {
		return
	}
	for key, value := range s.values {
		if !value.expires.After(now) {
			delete(s.values, key)
		}
	}
	s.pruneAt = now.Add(time.Minute)
}

// PostgresStore shares challenges and limits among control-plane replicas.
type PostgresStore struct{ db *pgxpool.Pool }

// NewPostgresStore initializes the shared short-lived challenge table.
func NewPostgresStore(ctx context.Context, db *pgxpool.Pool) (*PostgresStore, error) {
	tx, err := db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	if _, err = tx.Exec(ctx, "SELECT pg_advisory_xact_lock(1308925201)"); err != nil {
		return nil, err
	}
	if _, err = tx.Exec(ctx, `CREATE TABLE IF NOT EXISTS web_auth_challenges (
		key text PRIMARY KEY, value bytea, expires_at timestamptz NOT NULL, count integer NOT NULL DEFAULT 0
	)`); err != nil {
		return nil, err
	}
	if _, err = tx.Exec(ctx, `CREATE INDEX IF NOT EXISTS web_auth_challenges_expiry ON web_auth_challenges(expires_at)`); err != nil {
		return nil, err
	}
	return &PostgresStore{db: db}, tx.Commit(ctx)
}

// Put inserts a proof if there is no live proof at key.
func (s *PostgresStore) Put(ctx context.Context, key string, value []byte, now, expires time.Time) (bool, error) {
	tag, err := s.db.Exec(ctx, `INSERT INTO web_auth_challenges(key, value, expires_at)
		VALUES($1, $2, $3) ON CONFLICT(key) DO UPDATE SET value = $2, expires_at = $3
		WHERE web_auth_challenges.expires_at <= $4`, key, value, expires, now)
	return tag.RowsAffected() > 0, err
}

// Take atomically consumes the proof at key.
func (s *PostgresStore) Take(ctx context.Context, key string, now time.Time) ([]byte, error) {
	var value []byte
	err := s.db.QueryRow(ctx, `DELETE FROM web_auth_challenges WHERE key = $1
		RETURNING CASE WHEN expires_at > $2 THEN value ELSE NULL END`, key, now).Scan(&value)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return value, err
}

// Allow atomically records another request if its time window has capacity.
func (s *PostgresStore) Allow(ctx context.Context, key string, now time.Time, window time.Duration, limit int) (bool, error) {
	tag, err := s.db.Exec(ctx, `INSERT INTO web_auth_challenges(key, count, expires_at)
		VALUES($1, 1, $2) ON CONFLICT(key) DO UPDATE SET
		count = CASE WHEN web_auth_challenges.expires_at <= $3 THEN 1 ELSE web_auth_challenges.count + 1 END,
		expires_at = CASE WHEN web_auth_challenges.expires_at <= $3 THEN $2 ELSE web_auth_challenges.expires_at END
		WHERE web_auth_challenges.expires_at <= $3 OR web_auth_challenges.count < $4`, key, now.Add(window), now, limit)
	return tag.RowsAffected() > 0, err
}

// AllowToken serializes token consumption across replicas with a single conditional upsert.
func (s *PostgresStore) AllowToken(ctx context.Context, key string, now time.Time, interval time.Duration, burst int) (bool, error) {
	tag, err := s.db.Exec(ctx, `INSERT INTO web_auth_challenges(key, expires_at) VALUES($1, $2)
        ON CONFLICT(key) DO UPDATE SET expires_at = greatest($3, web_auth_challenges.expires_at) + $4::bigint * interval '1 microsecond'
        WHERE web_auth_challenges.expires_at <= $5`, key, now.Add(interval), now, interval.Microseconds(), now.Add(time.Duration(burst-1)*interval))
	return tag.RowsAffected() > 0, err
}

// Prune deletes expired proofs and counters. Call periodically from a worker.
func (s *PostgresStore) Prune(ctx context.Context, now time.Time) error {
	_, err := s.db.Exec(ctx, "DELETE FROM web_auth_challenges WHERE expires_at <= $1", now)
	return err
}
