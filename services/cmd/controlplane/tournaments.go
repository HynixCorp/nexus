package main

import (
	"context"
	"fmt"
	"math"
	"os"
	"strconv"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/tournaments"
	"github.com/jackc/pgx/v5/pgxpool"
)

func (ext *extensions) configureTournaments(ctx context.Context, pool *pgxpool.Pool, bus *cp.NATSBus) error {
	if os.Getenv("NEXUS_TOURNAMENTS_ENABLED") == "false" {
		return nil
	}
	store := tournaments.NewMemoryStore()
	if pool != nil {
		var err error
		store, err = tournaments.NewPostgresStore(ctx, pool)
		if err != nil {
			return err
		}
	}
	cfg := tournaments.DefaultConfig()
	for name, setting := range map[string]struct {
		dest     *time.Duration
		min, max time.Duration
	}{
		"PROVISION_TIMEOUT":  {&cfg.ProvisionTimeout, time.Second, 6 * time.Hour},
		"JOIN_TIMEOUT":       {&cfg.JoinTimeout, time.Second, 6 * time.Hour},
		"GAME_TIMEOUT":       {&cfg.GameTimeout, time.Second, 6 * time.Hour},
		"REVIEW_WINDOW":      {&cfg.ReviewWindow, time.Second, 6 * time.Hour},
		"MAX_EVENT_DURATION": {&cfg.MaxEventDuration, time.Second, 365 * 24 * time.Hour},
		"CUP_RETENTION":      {&cfg.CupRetention, 24 * time.Hour, 365 * 24 * time.Hour},
		"CUP_INACTIVITY":     {&cfg.CupInactivity, time.Hour, 90 * 24 * time.Hour},
	} {
		if raw := os.Getenv("NEXUS_TOURNAMENT_" + name); raw != "" {
			duration, err := time.ParseDuration(raw)
			if err != nil || duration < setting.min || duration > setting.max {
				return fmt.Errorf("NEXUS_TOURNAMENT_%s must be a duration from %s to %s", name, setting.min, setting.max)
			}
			*setting.dest = duration
		}
	}
	arenaLimit, communityPrizeCoins := cp.DefaultTournamentArenaLimit, int(cfg.CommunityPrizeCoins)
	for name, setting := range map[string]struct {
		dest     *int
		min, max int
	}{
		"MAX_ARENAS":            {&arenaLimit, 1, 128},
		"COMMUNITY_ACTIVE":      {&cfg.CommunityActive, 1, 10},
		"COMMUNITY_DAILY":       {&cfg.CommunityDaily, 1, 20},
		"FUNDED_DAILY":          {&cfg.FundedDaily, 1, 20},
		"COMMUNITY_PRIZE_COINS": {&communityPrizeCoins, 0, 1000},
		"MAX_EVENT_XP":          {&cfg.MaxEventXP, 1, 4},
	} {
		if raw := os.Getenv("NEXUS_TOURNAMENT_" + name); raw != "" {
			value, err := strconv.Atoi(raw)
			if err != nil || value < setting.min || value > setting.max {
				return fmt.Errorf("NEXUS_TOURNAMENT_%s must be an integer from %d to %d", name, setting.min, setting.max)
			}
			*setting.dest = value
		}
	}
	cfg.CommunityPrizeCoins = int64(communityPrizeCoins)
	deps := tournaments.Dependencies{
		Roles: ext.service.PlayerRoleIDs, ValidateLobby: ext.service.IsCurrentWebLinkIssuer,
		OnLobby: ext.service.PlayerOnWorkload, PlayerServer: bus.PlayerServer, Publish: bus.Publish,
		LobbyServers: func() []string {
			var ids []string
			for _, live := range bus.Servers() {
				if live.Event.GetKind() == v1.ServerKind_SERVER_KIND_LOBBY {
					ids = append(ids, live.Event.ServerId)
				}
			}
			return ids
		},
		Granter: ext.economy, Supporter: ext.economy.ActiveSupporterRank, ValidatePrize: ext.economy.CosmeticProducts,
		ValidateCatalog: ext.economy.CosmeticProducts, RetireArena: ext.service.RetireTournamentArena,
		CommunityPrizeCost: ext.economy.CommunityPrizeCost, PublishVerified: ext.service.PublishTournamentMatch,
		LinkedPlayers: func(ctx context.Context, id string) ([]string, error) {
			return ext.moderation.Alts(ctx, id, time.Now().Add(-30*24*time.Hour), math.MaxInt32)
		},
		AdmitSpectator: ext.service.AdmitTournamentSpectator,
		EnsureArena: func(ctx context.Context, a tournaments.Arena) (bool, error) {
			return ext.service.EnsureTournamentArena(ctx, a.ID, a.Game, a.Mode, [2][]*v1.PlayerRef{a.First, a.Second}, a.Featured)
		},
		Party: func(ctx context.Context, id string) (*v1.Party, error) {
			result, err := ext.service.GetParty(ctx, connect.NewRequest(&v1.GetPartyRequest{PlayerUuid: id}))
			if err != nil {
				return nil, err
			}
			return result.Msg.Party, nil
		},
		Player: func(ctx context.Context, id string) (*v1.PlayerRef, error) {
			result, err := ext.service.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: id}))
			if err != nil {
				return nil, err
			}
			return &v1.PlayerRef{Uuid: id, Name: result.Msg.Profile.GetName()}, nil
		},
		Announce: func(ctx context.Context, id, title, description string) error {
			if ext.growth == nil || os.Getenv("NEXUS_GROWTH_DISCORD_WEBHOOK") == "" {
				return nil
			}
			_, err := ext.growth.PublishGrowthAnnouncement(ctx, connect.NewRequest(&v1.PublishGrowthAnnouncementRequest{
				IdempotencyKey: id, Title: title, Description: description,
				Kind: v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_HIGHLIGHT,
			}))
			return err
		},
	}
	if ext.progression != nil {
		deps.Ratings = ext.progression.QueueRatings
	}
	s := tournaments.New(store, cfg, deps)
	if err := s.LoadSchedule(ctx, os.Getenv("NEXUS_TOURNAMENT_EVENT_CONFIG")); err != nil {
		return fmt.Errorf("load seasonal event schedule: %w", err)
	}
	if raw := os.Getenv("NEXUS_TOURNAMENT_EVENT_SCHEDULE"); raw != "" {
		if err := s.LoadScheduleJSON(ctx, []byte(raw)); err != nil {
			return fmt.Errorf("load seasonal event schedule JSON: %w", err)
		}
	}
	ext.tournaments = s
	ext.service.UseSeasonalModes(s.ModeAvailability)
	ext.service.ConfigureTournamentArenas(arenaLimit, s.AdmitArenaResult)
	ext.economy.UseSeasonalCatalog(s.CatalogAvailability)
	if ext.progression != nil {
		ext.progression.UseSeasonalXP(s.XPMultiplier)
	}
	return nil
}
