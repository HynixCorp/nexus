package economy

import (
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"slices"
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

// PostgresStore persists economy data in the control-plane database.
type PostgresStore struct{ pool *pgxpool.Pool }

// NewPostgresStore applies the economy migrations with a dedicated goose history.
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
		goose.WithTableName("goose_economy_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply economy migrations: %w", err)
	}
	return &PostgresStore{pool}, nil
}

type postgresTx struct {
	ctx context.Context
	pgx.Tx
	accounts map[string]*account
}

func scanAccount(row pgx.Row) (*account, error) {
	a := new(account)
	var coins, gems int64
	err := row.Scan(&a, &coins, &gems)
	a.Coins, a.Gems = coins, gems
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	a.prepare()
	return a, err
}

func (s *PostgresStore) read(ctx context.Context, player string) (*account, error) {
	return scanAccount(s.pool.QueryRow(ctx, `SELECT state, coins, gems FROM economy_accounts WHERE player_uuid=$1`, player))
}

func (s *PostgresStore) readSupporters(ctx context.Context, players []string) (map[string]*account, error) {
	query := s.pool.Query
	if tx, ok := ctx.Value(billingTxKey{}).(pgx.Tx); ok {
		query = tx.Query
	}
	rows, err := query(ctx, `SELECT player_uuid::text, state->'Entitlements'
		FROM economy_accounts WHERE player_uuid=ANY($1::text[]::uuid[])
		AND state->'Entitlements' <> '{}'::jsonb`, players)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	accounts := make(map[string]*account)
	for rows.Next() {
		var id string
		a := new(account)
		if err := rows.Scan(&id, &a.Entitlements); err != nil {
			return nil, err
		}
		accounts[id] = a
	}
	return accounts, rows.Err()
}

type billingTxKey struct{}

// WithBillingTransaction joins wallet reconciliation to an already-locked
// billing transaction on the same pool.
func WithBillingTransaction(ctx context.Context, tx pgx.Tx) context.Context {
	return context.WithValue(ctx, billingTxKey{}, tx)
}

func (s *PostgresStore) transact(ctx context.Context, players []string, run func(transaction) error) error {
	players = slices.Clone(players)
	slices.Sort(players)
	players = slices.Compact(players)
	apply := func(tx pgx.Tx) error {
		unit := postgresTx{ctx: ctx, Tx: tx, accounts: make(map[string]*account, len(players))}
		for _, id := range players {
			_, err := tx.Exec(ctx, `INSERT INTO economy_accounts (player_uuid) VALUES ($1) ON CONFLICT DO NOTHING`, id)
			if err != nil {
				return err
			}
			a, err := scanAccount(tx.QueryRow(ctx, `SELECT state, coins, gems FROM economy_accounts
				WHERE player_uuid=$1 FOR UPDATE`, id))
			if err != nil {
				return err
			}
			unit.accounts[id] = a
		}
		if err := run(unit); err != nil {
			return err
		}
		for _, id := range players {
			a := unit.accounts[id]
			if _, err := tx.Exec(ctx, `UPDATE economy_accounts SET state=$2, coins=$3, gems=$4 WHERE player_uuid=$1`,
				id, a, a.Coins, a.Gems); err != nil {
				return err
			}
		}
		return nil
	}
	if billing, ok := ctx.Value(billingTxKey{}).(pgx.Tx); ok {
		return pgx.BeginFunc(ctx, billing, apply)
	}
	return pgx.BeginFunc(ctx, s.pool, apply)
}

func (t postgresTx) account(id string) *account { return t.accounts[id] }

func (t postgresTx) operation(id, key string) (operation, error) {
	var op operation
	err := t.QueryRow(t.ctx, `SELECT fingerprint, receipt FROM economy_operations WHERE player_uuid=$1 AND operation_key=$2`,
		id, key).Scan(&op.Fingerprint, &op.Receipt)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return op, err
}

func (t postgresTx) saveOperation(id, key string, op operation) error {
	_, err := t.Exec(t.ctx, `INSERT INTO economy_operations VALUES ($1,$2,$3,$4)`, id, key, op.Fingerprint, op.Receipt)
	return err
}

func (t postgresTx) journal(e journalEntry) error {
	_, err := t.Exec(t.ctx, `INSERT INTO economy_journal (player_uuid,operation_key,actor,reason,coins,gems,at)
		VALUES ($1,$2,$3,$4,$5,$6,$7)`, e.Player, e.Key, e.Actor, e.Reason, e.Coins, e.Gems, e.At)
	return err
}

// earned reads the total when delta is zero and adds delta otherwise.
func (t postgresTx) earned(id, day string, delta int64) (int64, error) {
	query := `SELECT COALESCE((SELECT coins FROM economy_daily_earnings WHERE player_uuid=$1 AND day=$2::text::date),0)`
	args := []any{id, day}
	if delta != 0 {
		query = `INSERT INTO economy_daily_earnings VALUES ($1,$2::text::date,$3)
			ON CONFLICT (player_uuid, day) DO UPDATE SET coins=economy_daily_earnings.coins+EXCLUDED.coins RETURNING coins`
		args = append(args, delta)
	}
	var total int64
	err := t.QueryRow(t.ctx, query, args...).Scan(&total)
	return total, err
}

func (t postgresTx) claimMatch(key string, at time.Time) (bool, error) {
	result, err := t.Exec(t.ctx, `INSERT INTO economy_rewarded_matches VALUES ($1,$2) ON CONFLICT DO NOTHING`, key, at)
	return result.RowsAffected() == 1, err
}

func (t postgresTx) purchase(id, player string) (*purchase, error) {
	var p *purchase
	err := t.QueryRow(t.ctx, `SELECT data FROM economy_purchases WHERE id=$1 AND player_uuid=$2`, id, player).Scan(&p)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return p, err
}

func (t postgresTx) savePurchase(p *purchase) error {
	_, err := t.Exec(t.ctx, `INSERT INTO economy_purchases VALUES ($1,$2,$3,$4)
		ON CONFLICT (id) DO UPDATE SET data=EXCLUDED.data`, p.Id, p.PlayerUuid, p.PurchasedAt.AsTime(), p)
	return err
}

func (t postgresTx) gemPurchases(player string) ([]*purchase, error) {
	rows, err := t.Query(t.ctx, `SELECT data FROM economy_purchases
		WHERE player_uuid=$1 AND (data->>'currency')::integer=$2
		ORDER BY purchased_at DESC,id DESC`, player, gems)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (*purchase, error) {
		var p *purchase
		err := row.Scan(&p)
		return p, err
	})
}

func (t postgresTx) rewardEntries(player, keyPrefix string) ([]journalEntry, error) {
	rows, err := t.Query(t.ctx, `SELECT player_uuid::text,operation_key,actor,reason,coins,gems,at
		FROM economy_journal WHERE player_uuid=$1 AND starts_with(operation_key,$2) ORDER BY id`, player, keyPrefix)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[journalEntry])
}

func (t postgresTx) paymentException(pay Payment, order CheckoutOrder, reason string, at time.Time) (bool, error) {
	tag, err := t.Exec(t.ctx, `INSERT INTO economy_payment_exceptions
		(player_uuid,payment_id,order_id,reason,observed,expected,first_seen,last_seen)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$7) ON CONFLICT (player_uuid,payment_id) DO NOTHING`,
		pay.Player, pay.ID, pay.OrderID, reason, pay, order, at)
	if err != nil || tag.RowsAffected() == 1 {
		return err == nil, err
	}
	_, err = t.Exec(t.ctx, `UPDATE economy_payment_exceptions SET reason=$3,observed=$4,last_seen=$5
		WHERE player_uuid=$1 AND payment_id=$2`, pay.Player, pay.ID, reason, pay, at)
	return false, err
}

func (t postgresTx) attribute(a attribution) error {
	_, err := t.Exec(t.ctx, `INSERT INTO economy_attribution (purchase_id,code,currency,gross,refunded,payout,at)
		VALUES ($1,$2,$3,$4,$5,$6,$7)`, a.PurchaseID, a.Code, a.Currency, a.Gross, a.Refunded, a.Payout, a.At)
	return err
}

func (s *PostgresStore) history(ctx context.Context, player, before string, limit int) ([]*v1.EconomyPurchase, error) {
	rows, err := s.pool.Query(ctx, `SELECT data FROM economy_purchases WHERE player_uuid=$1
		AND ($2='' OR (purchased_at,id) < (SELECT purchased_at,id FROM economy_purchases WHERE player_uuid=$1 AND id=NULLIF($2,'')::uuid))
		ORDER BY purchased_at DESC,id DESC LIMIT $3`, player, before, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.EconomyPurchase, error) {
		var p purchase
		err := row.Scan(&p)
		return p.EconomyPurchase, err
	})
}

func (s *PostgresStore) payouts(ctx context.Context, from, until time.Time, code string) ([]*v1.CreatorPayout, error) {
	rows, err := s.pool.Query(ctx, `SELECT code,currency,SUM(gross),SUM(refunded),SUM(payout)
		FROM economy_attribution WHERE at >= $1 AND at < $2 AND ($3='' OR code=$3)
		GROUP BY code,currency ORDER BY code,currency`, from, until, code)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.CreatorPayout, error) {
		p := new(v1.CreatorPayout)
		err := row.Scan(&p.CreatorCode, &p.Currency, &p.GrossMinor, &p.RefundedMinor, &p.PayoutMinor)
		return p, err
	})
}

func (t postgresTx) emit(subject, player string) error {
	_, err := t.Exec(t.ctx, `INSERT INTO economy_outbox (subject, player_uuid) VALUES ($1,$2)`, subject, player)
	return err
}

func (s *PostgresStore) events(ctx context.Context) ([]event, error) {
	rows, err := s.pool.Query(ctx, `SELECT id,subject,player_uuid::text FROM economy_outbox ORDER BY id LIMIT 64`)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[event])
}

func (s *PostgresStore) ack(ctx context.Context, id int64) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM economy_outbox WHERE id=$1`, id)
	return err
}

func (t postgresTx) schedule(player string, due time.Time) error {
	if due.IsZero() {
		_, err := t.Exec(t.ctx, `DELETE FROM economy_expirations WHERE player_uuid=$1`, player)
		return err
	}
	_, err := t.Exec(t.ctx, `INSERT INTO economy_expirations VALUES ($1,$2)
		ON CONFLICT (player_uuid) DO UPDATE SET due=EXCLUDED.due`, player, due)
	return err
}

func (s *PostgresStore) expired(ctx context.Context, now time.Time) ([]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT player_uuid::text FROM economy_expirations WHERE due <= $1 ORDER BY due LIMIT 64`, now)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *PostgresStore) pruneMatchClaims(ctx context.Context, before time.Time) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM economy_rewarded_matches WHERE played_at < $1`, before)
	return err
}
