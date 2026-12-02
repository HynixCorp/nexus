package main

import (
	"context"
	"fmt"
	"os"
	"strconv"
	"time"

	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/jackc/pgx/v5/pgxpool"
)

type progressionExtension struct {
	*progression.Service
	gameServerReads bool
}

type progressionEconomy struct {
	*economy.Service
}

func (e progressionEconomy) GrantProgressionReward(ctx context.Context, player, key, reason string, reward progression.Reward) error {
	return e.Grant(ctx, economy.GrantRequest{
		PlayerUUID: player, Source: "progression", IdempotencyKey: key, Reason: reason,
		Coins: reward.Coins, Gems: reward.Gems, ItemIDs: reward.Items,
	})
}

func (ext *extensions) configureProgression(ctx context.Context, pool *pgxpool.Pool, cfgCP cp.Config) error {
	cfg, err := progression.LoadConfig(os.Getenv("NEXUS_PROGRESSION_CONFIG"))
	if err != nil {
		return fmt.Errorf("load progression configuration: %w", err)
	}
	ext.service.UseMinimumStats(cfg.IsBestStat)
	if raw := os.Getenv("NEXUS_PROGRESSION_ENABLED"); raw != "" {
		enabled, err := strconv.ParseBool(raw)
		if err != nil {
			return fmt.Errorf("parse NEXUS_PROGRESSION_ENABLED: %w", err)
		}
		if !enabled {
			return nil
		}
	}
	store := progression.NewMemoryStore()
	if pool != nil {
		store, err = progression.NewPostgresStore(ctx, pool)
		if err != nil {
			return err
		}
	}
	var rewards progression.Economy
	if ext.economy != nil {
		rewards = progressionEconomy{ext.economy}
	}
	service, err := progression.New(ctx, store, cfg, rewards)
	if err != nil {
		return err
	}
	ext.progression = &progressionExtension{
		Service:         service,
		gameServerReads: cfgCP.GameServerReads,
	}
	r := cfg.Ranked
	ext.service.UseRankedMatchmaking(ext.progression.QueueRatings, cp.RankedWindow{
		Initial: r.WindowInitial, Step: r.WindowStep, Maximum: r.WindowMaximum,
		Every: time.Duration(r.WindowEverySeconds) * time.Second,
	})
	return nil
}
