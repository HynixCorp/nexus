package main

import (
	"context"
	"fmt"
	"os"

	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/jackc/pgx/v5/pgxpool"
)

func configureEconomy(ctx context.Context, pool *pgxpool.Pool) (*economy.Service, error) {
	cfg, err := economy.LoadConfig(os.Getenv("NEXUS_ECONOMY_CONFIG"))
	if err != nil {
		return nil, fmt.Errorf("load economy config: %w", err)
	}
	var store economy.Store
	if pool == nil {
		store = economy.NewMemoryStore()
	} else {
		store, err = economy.NewPostgresStore(ctx, pool)
		if err != nil {
			return nil, err
		}
	}
	return economy.NewService(cfg, store), nil
}
