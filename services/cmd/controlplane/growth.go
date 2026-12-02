package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"sync"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/growth"
	"github.com/jackc/pgx/v5/pgxpool"
)

func (ext *extensions) configureGrowth(ctx context.Context, pool *pgxpool.Pool, bus *cp.NATSBus, log *slog.Logger) error {
	if err := ext.configureTournaments(ctx, pool, bus); err != nil {
		return err
	}
	if os.Getenv("NEXUS_GROWTH_ENABLED") == "false" {
		if pool == nil {
			return nil
		}
		return growth.UnbindEconomy(ctx, pool)
	}
	cfg, err := growth.ConfigFromEnv()
	if err != nil {
		return err
	}
	if cfg.DiscordEnabled && ext.auth == nil {
		return errors.New("Discord linking requires web authentication")
	}
	var store growth.Store = growth.NewMemoryStore()
	if pool != nil {
		postgres, err := growth.NewPostgresStore(ctx, pool)
		if err != nil {
			return err
		}
		if err := postgres.BindEconomy(ctx); err != nil {
			return err
		}
		store = postgres
	}
	directory := cp.SocialDirectory{Service: ext.service, Bus: bus}
	deps := growth.Dependencies{
		Granter: ext.economy, ValidateLobby: ext.service.IsCurrentWebLinkIssuer, Publish: bus.Publish,
		PlayerOnLobby: ext.service.PlayerOnWorkload,
		Online:        func(player string) bool { return bus.PlayerServer(player) != "" },
		ResolveName: func(ctx context.Context, name string) (string, error) {
			player, err := directory.Lookup(ctx, name)
			return player.GetUuid(), err
		},
		Profile: func(ctx context.Context, player string) (*v1.PlayerProfile, error) {
			response, err := ext.service.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: player}))
			if err != nil {
				return nil, err
			}
			return response.Msg.Profile, nil
		},
		GameType: growthGameTypes(bus),
	}
	deps.SupporterRank = ext.economy.ActiveSupporterRank
	if pool != nil {
		deps.ReferralRisk = growthReferralRisk(pool)
	}
	deps.GamesPlayed = ext.service.VerifiedGamesPlayed
	if ext.auth != nil {
		_, handler := ext.auth.Handler()
		origin := os.Getenv("NEXUS_WEB_ORIGIN")
		deps.RedeemLink = func(ctx context.Context, code, peer string, headers http.Header) (string, error) {
			client := nexusv1connect.NewAuthServiceClient(growthLocalHTTP{handler: handler, peer: peer}, "http://nexus.local")
			req := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: code})
			req.Header().Set("Origin", origin)
			for _, field := range []string{"X-Forwarded-For", "User-Agent"} {
				if value := headers.Values(field); len(value) > 0 {
					req.Header()[field] = value
				}
			}
			response, err := client.RedeemLinkCode(ctx, req)
			if err != nil {
				return "", err
			}
			return response.Msg.GetSession().GetPlayer().GetUuid(), nil
		}
	}
	ext.growth, err = growth.NewService(cfg, store, deps, log)
	return err
}

type growthLocalHTTP struct {
	handler http.Handler
	peer    string
}

func (c growthLocalHTTP) Do(req *http.Request) (*http.Response, error) {
	request := req.WithContext(req.Context())
	request.RemoteAddr = c.peer
	response := httptest.NewRecorder()
	c.handler.ServeHTTP(response, request)
	return response.Result(), nil
}

func growthGameTypes(bus *cp.NATSBus) func(string) string {
	var mu sync.Mutex
	var refresh time.Time
	var games map[string]string
	return func(server string) string {
		mu.Lock()
		defer mu.Unlock()
		now := time.Now()
		if now.After(refresh) {
			games = make(map[string]string)
			for _, live := range bus.Servers() {
				event := live.Event
				switch event.GetKind() {
				case v1.ServerKind_SERVER_KIND_MINIGAME, v1.ServerKind_SERVER_KIND_CUSTOM_GAME, v1.ServerKind_SERVER_KIND_PERSISTENT:
					games[event.ServerId] = event.GameType
				}
			}
			refresh = now.Add(time.Second)
		}
		return games[server]
	}
}

func growthReferralRisk(pool *pgxpool.Pool) func(context.Context, string, string, time.Time) (bool, bool, error) {
	return func(ctx context.Context, referrer, referee string, since time.Time) (observed, shared bool, err error) {
		err = pool.QueryRow(ctx, `
			WITH old AS (SELECT ip_hash FROM moderation_ip_observations WHERE player_uuid=$1::text::uuid AND last_seen >= $3),
			     newer AS (SELECT ip_hash FROM moderation_ip_observations WHERE player_uuid=$2::text::uuid AND last_seen >= $3)
			SELECT EXISTS (SELECT 1 FROM old) AND EXISTS (SELECT 1 FROM newer),
			       EXISTS (SELECT 1 FROM old JOIN newer USING(ip_hash))`, referrer, referee, since).Scan(&observed, &shared)
		return
	}
}
