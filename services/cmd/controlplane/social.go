package main

import (
	"context"
	"log/slog"
	"time"

	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/social"
	"github.com/jackc/pgx/v5/pgxpool"
)

func (ext *extensions) configureSocial(ctx context.Context, pool *pgxpool.Pool, bus *cp.NATSBus, log *slog.Logger) error {
	config, err := social.ConfigFromEnv()
	if err != nil {
		return err
	}
	store := social.NewMemoryStore()
	if pool != nil {
		store, err = social.NewPostgresStore(ctx, pool)
		if err != nil {
			return err
		}
	}
	var supporterRank func(context.Context, string) (string, error)
	if ext.economy != nil {
		supporterRank = ext.economy.ActiveSupporterRank
	}
	ext.social, err = social.New(store, config, social.Dependencies{
		SupporterRank: supporterRank,
		Directory:     cp.SocialDirectory{Service: ext.service, Bus: bus},
		Parties:       cp.SocialParties{Service: ext.service},
		Muted: func(ctx context.Context, player, server string, now time.Time) (bool, error) {
			return moderation.HasActiveMute(ctx, ext.moderation, player, server, now)
		},
		ValidateLobby: ext.service.IsCurrentWebLinkIssuer,
		Logger:        log,
	})
	if err == nil {
		ext.service.UseSocialPartyCommands(ext.social.ChangeLegacyParty)
	}
	return err
}
