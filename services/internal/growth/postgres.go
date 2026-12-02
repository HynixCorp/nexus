package growth

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

//go:embed migrations/*.sql
var migrations embed.FS

// PostgresStore shares growth state across control-plane replicas.
type PostgresStore struct{ pool *pgxpool.Pool }

// NewPostgresStore applies growth migrations using its own goose version table.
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
		goose.WithTableName("goose_growth_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply growth migrations: %w", err)
	}
	return &PostgresStore{pool: pool}, nil
}

type postgresTx struct {
	pgx.Tx
	ctx context.Context
}

func (s *PostgresStore) update(ctx context.Context, scope string, fn func(transaction) error) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock_shared(743018004)"); err != nil {
			return err
		}
		if scope != "" {
			if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1, 43191255))", scope); err != nil {
				return err
			}
		}
		return fn(postgresTx{Tx: tx, ctx: ctx})
	})
}

func (tx postgresTx) get(key string, value any) (bool, error) {
	var data []byte
	err := tx.QueryRow(tx.ctx, "SELECT value FROM growth_state WHERE key=$1", key).Scan(&data)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return true, json.Unmarshal(data, value)
}

func (tx postgresTx) put(key string, value any) error {
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	_, err = tx.Exec(tx.ctx, `INSERT INTO growth_state VALUES($1,$2)
		ON CONFLICT(key) DO UPDATE SET value=excluded.value`, key, data)
	return err
}

func (tx postgresTx) remove(key string) error {
	_, err := tx.Exec(tx.ctx, "DELETE FROM growth_state WHERE key=$1", key)
	return err
}

func (tx postgresTx) enqueue(j job) error {
	_, err := tx.Exec(tx.ctx, `INSERT INTO growth_outbox(id,kind,player,payload,due)
		VALUES($1,$2,$3,$4,$5) ON CONFLICT(id) DO NOTHING`, j.ID, j.Kind, j.Player, j.Payload, j.Due)
	return err
}

func (tx postgresTx) pending(id string) (bool, error) {
	var exists bool
	err := tx.QueryRow(tx.ctx, "SELECT EXISTS (SELECT 1 FROM growth_outbox WHERE id=$1)", id).Scan(&exists)
	return exists, err
}

func (s *PostgresStore) keys(ctx context.Context, prefix, after string, limit int) ([]string, error) {
	// Namespace prefixes end in ':' and all keys are indexed with bytewise collation.
	rows, err := s.pool.Query(ctx, "SELECT key FROM growth_state WHERE key >= $1 AND key < $2 AND key > $3 ORDER BY key LIMIT $4",
		prefix, prefix[:len(prefix)-1]+";", after, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *PostgresStore) take(ctx context.Context, now time.Time) (*job, error) {
	var j job
	err := s.pool.QueryRow(ctx, `UPDATE growth_outbox SET attempts=attempts+1, due=$2
		WHERE id=(SELECT id FROM growth_outbox WHERE due<=$1 ORDER BY due,id LIMIT 1 FOR UPDATE SKIP LOCKED)
		RETURNING id,kind,player,payload,attempts,due`, now, now.Add(30*time.Second)).
		Scan(&j.ID, &j.Kind, &j.Player, &j.Payload, &j.Attempts, &j.Due)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return &j, err
}

func (s *PostgresStore) finish(ctx context.Context, j job, retry time.Time) error {
	if retry.IsZero() {
		_, err := s.pool.Exec(ctx, "DELETE FROM growth_outbox WHERE id=$1 AND attempts=$2", j.ID, j.Attempts)
		return err
	}
	_, err := s.pool.Exec(ctx, "UPDATE growth_outbox SET due=$3 WHERE id=$1 AND attempts=$2", j.ID, j.Attempts, retry)
	return err
}

func (tx postgresTx) record(e event) error {
	_, err := tx.recordOnce(e)
	return err
}

func (tx postgresTx) recordOnce(e event) (bool, error) {
	date := day(e.At)
	var err error
	// Playtime is in the same transaction as the advancing presence cursor.
	// The cursor already deduplicates it, avoiding a row per player heartbeat.
	if e.Kind != "playtime" {
		tag, err := tx.Exec(tx.ctx, `INSERT INTO growth_event_ids(id,player,day)
			SELECT $1, nullif($2,'')::uuid, $3::date
			WHERE NOT EXISTS (SELECT 1 FROM growth_retention WHERE $3::date < cutoff)
			ON CONFLICT DO NOTHING`, e.ID, e.Player, date)
		if err != nil || tag.RowsAffected() == 0 {
			return false, err
		}
	}
	switch e.Kind {
	case "playtime":
		_, err = tx.Exec(tx.ctx, `INSERT INTO growth_playtime
			SELECT $1::date,$2,$3 WHERE NOT EXISTS (SELECT 1 FROM growth_retention WHERE $1::date < cutoff)
			ON CONFLICT(day,game) DO UPDATE SET seconds=growth_playtime.seconds+excluded.seconds`, date, e.Game, e.Seconds)
		return err == nil, err
	case "refund", "purchase":
		if e.Currency != "" {
			_, err = tx.Exec(tx.ctx, `INSERT INTO growth_revenue VALUES($1,$2,$3,$4,$5,$6)
				ON CONFLICT(day,product,currency) DO UPDATE SET gross=growth_revenue.gross+excluded.gross,
				refunds=growth_revenue.refunds+excluded.refunds,purchases=growth_revenue.purchases+excluded.purchases`,
				date, e.Product, e.Currency, e.Gross, e.Refund, count(e.Kind == "purchase"))
			if err != nil {
				return false, err
			}
		}
	}
	active := isActivity(e.Kind)
	if active {
		_, err = tx.Exec(tx.ctx, `INSERT INTO growth_first_activity VALUES($1,$2)
			ON CONFLICT(player) DO UPDATE SET day=least(growth_first_activity.day,excluded.day)
			WHERE growth_first_activity.day > excluded.day`, e.Player, date)
		if err != nil {
			return false, err
		}
	}
	if !active && e.Kind != "checkout" && e.Kind != "purchase" && e.Kind != "vote" && e.Kind != "referral" {
		return true, nil
	}
	_, err = tx.Exec(tx.ctx, `INSERT INTO growth_activity(day,player,active,joined,checkout,paid,votes,referrals,session_starts,session_ends)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) ON CONFLICT(day,player) DO UPDATE SET
		active=growth_activity.active OR excluded.active, joined=growth_activity.joined OR excluded.joined,
		checkout=growth_activity.checkout OR excluded.checkout, paid=growth_activity.paid OR excluded.paid,
		votes=growth_activity.votes+excluded.votes, referrals=growth_activity.referrals+excluded.referrals,
		session_starts=growth_activity.session_starts+excluded.session_starts, session_ends=growth_activity.session_ends+excluded.session_ends`,
		date, e.Player, active, e.Kind == "game_join", e.Kind == "checkout", e.Kind == "purchase" && e.Currency != "", count(e.Kind == "vote"), count(e.Kind == "referral"),
		count(e.Kind == "session_start"), count(e.Kind == "session_end"))
	return err == nil, err
}
