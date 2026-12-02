package preferences

import (
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

//go:embed migrations/*.sql
var migrations embed.FS

// PostgresStore persists preference documents in PostgreSQL.
type PostgresStore struct {
	pool *pgxpool.Pool
}

// NewPostgresStore applies the independent preferences migration history and uses the supplied pool.
func NewPostgresStore(ctx context.Context, pool *pgxpool.Pool) (*PostgresStore, error) {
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
		goose.WithTableName("goose_preferences_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply preference migrations: %w", err)
	}
	return &PostgresStore{pool: pool}, nil
}

func (s *PostgresStore) list(ctx context.Context, target scope) ([]document, error) {
	rows, err := s.pool.Query(ctx, `SELECT slot, data, version FROM preference_documents
		WHERE owner_key=$1 AND namespace=$2 ORDER BY slot`, target.owner, target.namespace)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (document, error) {
		var d document
		err := row.Scan(&d.slot, &d.data, &d.version)
		return d, err
	})
}

func lockOwner(ctx context.Context, tx pgx.Tx, owner string) error {
	_, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1, 719432))", owner)
	return err
}

func (s *PostgresStore) put(ctx context.Context, target scope, next document) (document, error) {
	if len(next.data) == 0 {
		next.data = []byte{}
	}
	err := pgx.BeginTxFunc(ctx, s.pool, pgx.TxOptions{IsoLevel: pgx.ReadCommitted}, func(tx pgx.Tx) error {
		if err := lockOwner(ctx, tx, target.owner); err != nil {
			return err
		}
		if next.version > 0 {
			return tx.QueryRow(ctx, `UPDATE preference_documents SET data=$4, version=nextval('preference_document_version')
				WHERE owner_key=$1 AND namespace=$2 AND slot=$3 AND version=$5 RETURNING version`,
				target.owner, target.namespace, next.slot, next.data, next.version).Scan(&next.version)
		}
		var allowed bool
		if err := tx.QueryRow(ctx, `SELECT count(DISTINCT namespace) < $3 OR coalesce(bool_or(namespace=$2), false)
			FROM preference_documents WHERE owner_key=$1`, target.owner, target.namespace, maxNamespaces).Scan(&allowed); err != nil {
			return err
		}
		if !allowed {
			return errLimit
		}
		return tx.QueryRow(ctx, `INSERT INTO preference_documents(owner_key, namespace, slot, data)
			VALUES ($1,$2,$3,$4) ON CONFLICT DO NOTHING RETURNING version`,
			target.owner, target.namespace, next.slot, next.data).Scan(&next.version)
	})
	if errors.Is(err, pgx.ErrNoRows) {
		err = errConflict
	}
	return next, err
}

func (s *PostgresStore) remove(ctx context.Context, target scope, slot int32, expected int64) error {
	return pgx.BeginTxFunc(ctx, s.pool, pgx.TxOptions{IsoLevel: pgx.ReadCommitted}, func(tx pgx.Tx) error {
		if err := lockOwner(ctx, tx, target.owner); err != nil {
			return err
		}
		result, err := tx.Exec(ctx, `DELETE FROM preference_documents
			WHERE owner_key=$1 AND namespace=$2 AND slot=$3 AND version=$4`, target.owner, target.namespace, slot, expected)
		if err == nil && result.RowsAffected() == 0 {
			return errConflict
		}
		return err
	})
}
