package social

import (
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

//go:embed migrations/*.sql
var migrations embed.FS

type postgresStore struct {
	pool   *pgxpool.Pool
	writer chan struct{}
}

// NewPostgresStore applies the social schema with a dedicated goose version table.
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
		goose.WithTableName("goose_social_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply social migrations: %w", err)
	}
	return &postgresStore{pool: pool, writer: make(chan struct{}, 1)}, nil
}

// All social updates use the same advisory lock, including XP ingestion. Core
// party mutations can run under this lock. Core never takes it in a transaction.
const socialWriteLock int64 = 5640006699611027

type postgresTx struct {
	ctx context.Context
	tx  pgx.Tx
}

func (p *postgresStore) read(ctx context.Context, apply func(transaction) error) error {
	return pgx.BeginTxFunc(ctx, p.pool, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly},
		func(tx pgx.Tx) error { return apply(postgresTx{ctx, tx}) })
}

func (p *postgresStore) write(ctx context.Context, apply func(transaction) error) error {
	select {
	case p.writer <- struct{}{}:
		defer func() { <-p.writer }()
	case <-ctx.Done():
		return ctx.Err()
	}
	return pgx.BeginFunc(ctx, p.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock($1)", socialWriteLock); err != nil {
			return err
		}
		return apply(postgresTx{ctx, tx})
	})
}

func (p *postgresStore) deliver(ctx context.Context, now time.Time, send func([]byte) error) (delivered bool, err error) {
	err = pgx.BeginFunc(ctx, p.pool, func(tx pgx.Tx) error {
		var seq int64
		var event pendingEvent
		err := tx.QueryRow(ctx, "SELECT sequence, event, expires_at FROM social_outbox ORDER BY sequence LIMIT 1 FOR UPDATE SKIP LOCKED").
			Scan(&seq, &event.payload, &event.expires)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		if event.expires.After(now) {
			if err := send(event.payload); err != nil {
				return err
			}
		}
		_, err = tx.Exec(ctx, "DELETE FROM social_outbox WHERE sequence = $1", seq)
		delivered = err == nil
		return err
	})
	return delivered, err
}

func (p *postgresStore) prune(ctx context.Context, now time.Time) error {
	_, err := p.pool.Exec(ctx, "DELETE FROM social_records WHERE expires_at <= $1", now)
	return err
}

func (p postgresTx) get(k key) (record, bool, error) {
	r := record{key: k}
	var expiry pgtype.Timestamptz
	err := p.tx.QueryRow(p.ctx, `SELECT document, expires_at FROM social_records WHERE kind = $1 AND owner = $2 AND id = $3`,
		k.kind, k.owner, k.id).Scan(&r.value, &expiry)
	r.expires = expiry.Time
	if errors.Is(err, pgx.ErrNoRows) {
		return r, false, nil
	}
	return r, err == nil, err
}

func (p postgresTx) list(kind, owner string) ([]record, error) {
	query := `SELECT owner, id, document, expires_at FROM social_records WHERE kind = $1`
	args := []any{kind}
	if owner != "" {
		query += " AND owner = $2"
		args = append(args, owner)
	}
	rows, err := p.tx.Query(p.ctx, query+" ORDER BY owner, id", args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (record, error) {
		var value record
		var expiry pgtype.Timestamptz
		err := row.Scan(&value.owner, &value.id, &value.value, &expiry)
		value.kind, value.expires = kind, expiry.Time
		return value, err
	})
}

func (p postgresTx) put(r record) error {
	_, err := p.tx.Exec(p.ctx, `INSERT INTO social_records(kind, owner, id, document, expires_at) VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (kind, owner, id) DO UPDATE SET document = excluded.document, expires_at = excluded.expires_at`,
		r.kind, r.owner, r.id, r.value, pgtype.Timestamptz{Time: r.expires, Valid: !r.expires.IsZero()})
	return err
}

func (p postgresTx) remove(k key) error {
	_, err := p.tx.Exec(p.ctx, "DELETE FROM social_records WHERE kind = $1 AND owner = $2 AND id = $3",
		k.kind, k.owner, k.id)
	return err
}

func (p postgresTx) emit(event pendingEvent) error {
	_, err := p.tx.Exec(p.ctx, "INSERT INTO social_outbox(event, expires_at) VALUES ($1, $2)", event.payload, event.expires)
	return err
}

func (p postgresTx) claimMatch(id string) (bool, error) {
	tag, err := p.tx.Exec(p.ctx, "INSERT INTO social_match_results(id) VALUES ($1) ON CONFLICT DO NOTHING", id)
	return tag.RowsAffected() == 1, err
}

func (p postgresTx) topGuilds(limit int) ([]*v1.SocialGuild, error) {
	rows, err := p.tx.Query(p.ctx, `SELECT document FROM social_records WHERE kind = 'guild'
		ORDER BY COALESCE((document->>'xp')::bigint, 0) DESC, id LIMIT $1`, limit)
	if err != nil {
		return nil, err
	}
	documents, err := pgx.CollectRows(rows, pgx.RowTo[[]byte])
	if err != nil {
		return nil, err
	}
	records := make([]record, 0, len(documents))
	for _, document := range documents {
		records = append(records, record{value: document})
	}
	return decodeRecords[*v1.SocialGuild](records)
}
