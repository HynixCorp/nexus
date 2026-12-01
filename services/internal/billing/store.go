package billing

import (
	"context"
	"errors"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Account is the Stripe Customer established for this player's account.
type Account interface {
	Customer() string
	SetCustomer(string) error
	SetPlan(string) error
}

// Store serializes checkout and plan updates for each player across replicas.
type Store interface {
	WithAccount(context.Context, string, func(Account) error) error
}

// PlanWriter applies a provider-verified plan to the control plane in the same
// transaction. The control plane's writer also reconciles what the plan covers:
// after a downgrade it pauses the servers and custom domains beyond the new
// limits, without deleting any, so the entitlement and its enforcement commit
// together with the customer binding.
type PlanWriter func(ctx context.Context, tx pgx.Tx, playerID, plan string) error

// PostgresStore persists Stripe customer bindings in the control-plane database.
type PostgresStore struct {
	db        *pgxpool.Pool
	writePlan PlanWriter
}

// NewPostgresStore initializes customer storage. Run after control-plane migrations.
func NewPostgresStore(ctx context.Context, db *pgxpool.Pool, writePlan PlanWriter) (*PostgresStore, error) {
	if db == nil || writePlan == nil {
		return nil, errors.New("billing requires a database and plan writer")
	}
	tx, err := db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	if _, err = tx.Exec(ctx, "SELECT pg_advisory_xact_lock(1308925202)"); err != nil {
		return nil, err
	}
	if _, err = tx.Exec(ctx, `CREATE TABLE IF NOT EXISTS web_billing_customers (
		player_id text PRIMARY KEY, customer_id text UNIQUE
	)`); err != nil {
		return nil, err
	}
	return &PostgresStore{db: db, writePlan: writePlan}, tx.Commit(ctx)
}

// WithAccount serializes operations for one player. A callback error rolls back changes.
func (s *PostgresStore) WithAccount(ctx context.Context, player string, run func(Account) error) error {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	if _, err := tx.Exec(ctx, `INSERT INTO web_billing_customers(player_id) VALUES($1) ON CONFLICT DO NOTHING`, player); err != nil {
		return err
	}
	a := &postgresAccount{ctx: ctx, tx: tx, player: player, writePlan: s.writePlan}
	if err := tx.QueryRow(ctx, `SELECT COALESCE(customer_id, '') FROM web_billing_customers WHERE player_id = $1 FOR UPDATE`, player).Scan(&a.customer); err != nil {
		return err
	}
	if err := run(a); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

type postgresAccount struct {
	ctx              context.Context
	tx               pgx.Tx
	player, customer string
	writePlan        PlanWriter
}

func (a *postgresAccount) Customer() string { return a.customer }

func (a *postgresAccount) SetCustomer(customer string) error {
	if _, err := a.tx.Exec(a.ctx, `UPDATE web_billing_customers SET customer_id = $2 WHERE player_id = $1`, a.player, customer); err != nil {
		return err
	}
	a.customer = customer
	return nil
}

func (a *postgresAccount) SetPlan(plan string) error {
	return a.writePlan(a.ctx, a.tx, a.player, plan)
}
