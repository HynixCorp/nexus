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
		existing, err := listNamespaces(ctx, tx, target.owner)
		if err != nil {
			return err
		}
		if !canCreateNamespace(target.namespace, existing) {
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

func (s *PostgresStore) namespaces(ctx context.Context, owner string) ([]namespaceRevision, error) {
	return listNamespaces(ctx, s.pool, owner)
}

func listNamespaces(ctx context.Context, db interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}, owner string) ([]namespaceRevision, error) {
	rows, err := db.Query(ctx, `SELECT namespace, max(version) FROM preference_documents
		WHERE owner_key=$1 GROUP BY namespace ORDER BY namespace COLLATE "C"`, owner)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (namespaceRevision, error) {
		var ns namespaceRevision
		err := row.Scan(&ns.name, &ns.version)
		return ns, err
	})
}

func (s *PostgresStore) clear(ctx context.Context, target scope, version int64) error {
	return pgx.BeginTxFunc(ctx, s.pool, pgx.TxOptions{IsoLevel: pgx.ReadCommitted}, func(tx pgx.Tx) error {
		if err := lockOwner(ctx, tx, target.owner); err != nil {
			return err
		}
		var latest int64
		if err := tx.QueryRow(ctx, `SELECT coalesce(max(version), 0) FROM preference_documents
			WHERE owner_key=$1 AND namespace=$2`, target.owner, target.namespace).Scan(&latest); err != nil {
			return err
		}
		if latest == 0 {
			return nil
		}
		if latest != version {
			return errConflict
		}
		_, err := tx.Exec(ctx, `DELETE FROM preference_documents WHERE owner_key=$1 AND namespace=$2`, target.owner, target.namespace)
		return err
	})
}
