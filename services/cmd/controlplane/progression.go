package main

import (
	"context"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/jackc/pgx/v5/pgxpool"
	"k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

type progressionExtension struct {
	*progression.Service
	eligible        progression.MatchEligibility
	gameServerReads bool
	matchArchive    *pgxpool.Pool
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

func (ext *extensions) configureProgression(ctx context.Context, pool *pgxpool.Pool, catalog client.Reader, cfgCP cp.Config) error {
	if raw := os.Getenv("NEXUS_PROGRESSION_ENABLED"); raw != "" {
		enabled, err := strconv.ParseBool(raw)
		if err != nil {
			return fmt.Errorf("parse NEXUS_PROGRESSION_ENABLED: %w", err)
		}
		if !enabled {
			return nil
		}
	}
	cfg, err := progression.LoadConfig(os.Getenv("NEXUS_PROGRESSION_CONFIG"))
	if err != nil {
		return fmt.Errorf("load progression configuration: %w", err)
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
		eligible:        officialProgressionMatch(catalog, cfgCP.Namespace),
		gameServerReads: cfgCP.GameServerReads,
		matchArchive:    pool,
	}
	r := cfg.Ranked
	ext.service.UseRankedMatchmaking(ext.progression.QueueRatings, cp.RankedWindow{
		Initial: r.WindowInitial, Step: r.WindowStep, Maximum: r.WindowMaximum,
		Every: time.Duration(r.WindowEverySeconds) * time.Second,
	})
	return nil
}

func officialProgressionMatch(catalog client.Reader, namespace string) progression.MatchEligibility {
	return func(ctx context.Context, event *v1.MatchResultEvent) (bool, error) {
		var server api.MinecraftServer
		err := catalog.Get(ctx, client.ObjectKey{Namespace: namespace, Name: event.ServerId}, &server)
		if errors.IsNotFound(err) {
			// Historical results can still count toward aggregate stats after
			// their server has retired.
			return false, nil
		}
		if err != nil {
			return false, err
		}
		result := event.GetResult()
		if server.Spec.Kind != api.KindMinigame || server.Spec.GameType != result.GetGameType() {
			return false, nil
		}
		if strings.Contains(result.GetMode(), "ranked") {
			return server.Spec.Settings["game.mode"] == result.GetMode(), nil
		}
		return !strings.Contains(server.Spec.Settings["game.mode"], "ranked"), nil
	}
}
