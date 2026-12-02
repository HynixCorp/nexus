package main

import (
	"context"
	"crypto/ed25519"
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
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/jackc/pgx/v5/pgxpool"
)

func (ext *extensions) configureGrowth(ctx context.Context, pool *pgxpool.Pool, bus *cp.NATSBus, signingKey ed25519.PrivateKey, key ed25519.PublicKey, log *slog.Logger) error {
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
	if ext.progression != nil && len(signingKey) != 0 {
		_, handler := ext.progression.Handler(key, ext.service, ext.progression.gameServerReads, log)
		progression := nexusv1connect.NewProgressionServiceClient(growthLocalHTTP{handler: handler}, "http://nexus.local",
			connect.WithInterceptors(growthReadCredential(signingKey)))
		deps.GamesPlayed = func(ctx context.Context, player string) (int64, error) {
			response, err := progression.GetProgressionProfile(ctx, connect.NewRequest(&v1.GetProgressionProfileRequest{
				PlayerUuid: player, ActorUuid: player,
			}))
			if err != nil {
				return 0, err
			}
			var total int64
			for _, game := range response.Msg.GetProfile().GetGames() {
				total += min(1_000_000, max(0, game.GetLifetime()["games_played"]))
			}
			return total, nil
		}
	} else {
		deps.GamesPlayed = growthGamesPlayed(ext.service)
	}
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

func growthReadCredential(key ed25519.PrivateKey) connect.UnaryInterceptorFunc {
	return func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			now := time.Now()
			token, err := platform.SignToken(key, platform.Claims{
				Subject: "proxy:growth", Role: "proxy", IssuedAt: now.Unix(), ExpiresAt: now.Add(time.Minute).Unix(),
			})
			if err != nil {
				return nil, err
			}
			req.Header().Set("Authorization", "Bearer "+token)
			return next(ctx, req)
		}
	}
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

func growthGamesPlayed(service *cp.Service) func(context.Context, string) (int64, error) {
	// The match-result ledger also covers accounts that played before the
	// progression module was deployed.
	games := []string{"arcade", "bedwars", "bridge", "buildbattle", "ctf", "duels", "fightclub",
		"hungergames", "kitpvp", "meetup", "murdermystery", "skywars", "tntgames", "uhc"}
	return func(ctx context.Context, player string) (int64, error) {
		var total int64
		for _, game := range games {
			response, err := service.GetStats(ctx, connect.NewRequest(&v1.GetStatsRequest{Uuid: player, GameType: game}))
			if err != nil {
				return 0, err
			}
			for _, entry := range response.Msg.GetStats().GetStats() {
				if entry.Key == "games_played" {
					total += min(1_000_000, max(0, entry.Value))
				}
			}
		}
		return total, nil
	}
}
