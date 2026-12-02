package growth

import (
	"context"
	"errors"
	"log/slog"
	"os"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const firstPlayer = "10000000-0000-4000-8000-000000000001"
const secondPlayer = "10000000-0000-4000-8000-000000000002"
const thirdPlayer = "10000000-0000-4000-8000-000000000003"

func eachStore(t *testing.T, run func(*testing.T, Store)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) { run(t, postgresStore(t)) })
}

func postgresStore(t *testing.T) *PostgresStore {
	t.Helper()
	address := os.Getenv("NEXUS_TEST_POSTGRES_URL")
	if address == "" {
		t.Skip("NEXUS_TEST_POSTGRES_URL is unset")
	}
	ctx := t.Context()
	base, err := pgxpool.New(ctx, address)
	if err != nil {
		t.Fatal(err)
	}
	schema := pgx.Identifier{"growth_" + uuid.NewString()}.Sanitize()
	if _, err = base.Exec(ctx, "CREATE SCHEMA "+schema); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		defer base.Close()
		if _, err := base.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE"); err != nil {
			t.Error(err)
		}
	})
	conf, err := pgxpool.ParseConfig(address)
	if err != nil {
		t.Fatal(err)
	}
	conf.ConnConfig.RuntimeParams["search_path"] = schema
	pool, err := pgxpool.NewWithConfig(ctx, conf)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	store, err := NewPostgresStore(ctx, pool)
	if err != nil {
		t.Fatal(err)
	}
	return store
}

type grants map[string]economy.GrantRequest

func (g grants) Grant(_ context.Context, req economy.GrantRequest) error {
	g[req.IdempotencyKey] = req
	return nil
}

func testService(t *testing.T, db Store, cfg Config, deps Dependencies, now *time.Time) *Service {
	t.Helper()
	if deps.Publish == nil {
		deps.Publish = func(context.Context, string, []byte) error { return nil }
	}
	service, err := NewService(cfg, db, deps, slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	service.now = func() time.Time { return *now }
	return service
}

func drain(t *testing.T, s *Service) {
	t.Helper()
	for range 100 {
		if !s.deliver(t.Context()) {
			return
		}
	}
	t.Fatal("outbox did not drain")
}

func TestDailyRewardUTCAndRetry(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Date(2026, 12, 2, 23, 59, 59, 0, time.UTC)
		g := grants{}
		s := testService(t, db, DefaultConfig(), Dependencies{Granter: g, SupporterRank: func(context.Context, string) (string, error) {
			return "lantern", nil
		}}, &now)
		var wg sync.WaitGroup
		for range 10 {
			wg.Go(func() {
				r, err := s.daily(ctx, firstPlayer, "2026-12-02", true)
				if err != nil || !r.GetClaimed() || !r.GetRewardPending() || r.GetStreak() != 1 {
					t.Errorf("claim = %v, %v", r, err)
				}
			})
		}
		wg.Wait()
		drain(t, s)
		now = now.Add(time.Second)
		r, err := s.daily(ctx, firstPlayer, "2026-12-02", true)
		if err != nil || r.GetRewardPending() || r.GetStreak() != 1 || len(g) != 1 {
			t.Fatalf("replay: %v, %v; %v", r, err, g)
		}

		now = now.AddDate(0, 0, 1)
		r, err = s.daily(ctx, firstPlayer, "2026-12-04", true)
		if err != nil || r.GetStreak() != 2 || r.GetRewardCoins() != 15 || r.GetSupporterGrace() {
			t.Fatalf("grace: %v, %v", r, err)
		}
		now = now.AddDate(0, 0, 2)
		r, err = s.daily(ctx, firstPlayer, "2026-12-06", true)
		if err != nil || r.GetStreak() != 1 || r.GetRewardCoins() != 10 {
			t.Fatalf("reset: %v, %v", r, err)
		}
		if _, err = s.daily(ctx, firstPlayer, "2026-12-05", true); !errors.Is(err, errIneligible) {
			t.Fatal(err)
		}
	})
}

func TestVoteReplayCooldownAndParty(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Date(2026, 12, 2, 23, 59, 0, 0, time.UTC)
		cfg := DefaultConfig()
		cfg.VotePartyThreshold, cfg.VotePartyCoins = 2, 32
		site := VoteSite{ID: "example", Service: "Example", DisplayName: "Example", URL: "https://example.com/vote",
			token: []byte("known-votifier-token"), CooldownMinutes: 60, RewardCoins: 10}
		cfg.VoteSites = []VoteSite{site}
		g := grants{}
		s := testService(t, db, cfg, Dependencies{Granter: g}, &now)
		vote := receivedVote{site: site, player: firstPlayer, cast: now}
		for range 2 {
			if err := s.acceptVote(ctx, vote); err != nil {
				t.Fatal(err)
			}
		}
		now = now.Add(time.Minute)
		vote.cast = now
		if err := s.acceptVote(ctx, vote); err != nil {
			t.Fatal(err)
		}
		drain(t, s)
		if len(g) != 1 {
			t.Fatalf("cooldown must leave one grant, got %d", len(g))
		}
		vote.player = secondPlayer
		if err := s.acceptVote(ctx, vote); err != nil {
			t.Fatal(err)
		}
		drain(t, s)
		if len(g) != 4 {
			t.Fatalf("expected two vote and two party grants, got %v", g)
		}
		now = now.Add(61 * time.Minute)
		if err := s.acceptVote(ctx, vote); !errors.Is(err, errInvalid) {
			t.Fatalf("old timestamp: %v", err)
		}
		vote.player, vote.cast = firstPlayer, now
		if err := s.acceptVote(ctx, vote); err != nil {
			t.Fatal(err)
		}
		rpcCtx := context.WithValue(ctx, actorKey{}, firstPlayer)
		response, err := s.GetVoteStatus(rpcCtx, connect.NewRequest(&v1.GetVoteStatusRequest{}))
		if err != nil || response.Msg.Streak != 2 || response.Msg.PartyVotes != 1 || len(response.Msg.Sites) != 1 {
			t.Fatalf("vote status: %v, %v", response, err)
		}
	})
}

func TestReferralAgeSharedDigestMilestoneAndCaps(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Date(2026, 12, 2, 12, 0, 0, 0, time.UTC)
		cfg := DefaultConfig()
		cfg.ReferralMonthlyCap, cfg.ReferralLifetimeCap = 1, 1
		g := grants{}
		ages := map[string]time.Time{firstPlayer: now.AddDate(0, 0, -8), secondPlayer: now.AddDate(0, 0, -3), thirdPlayer: now}
		games := map[string]int64{}
		shared, observed := false, true
		s := testService(t, db, cfg, Dependencies{Granter: g,
			Profile: func(_ context.Context, player string) (*v1.PlayerProfile, error) {
				return &v1.PlayerProfile{Uuid: player, FirstSeen: timestamppb.New(ages[player])}, nil
			},
			GamesPlayed:  func(_ context.Context, player string) (int64, error) { return games[player], nil },
			ReferralRisk: func(context.Context, string, string, time.Time) (bool, bool, error) { return observed, shared, nil },
		}, &now)
		issuer := context.WithValue(ctx, actorKey{}, firstPlayer)
		code, err := s.GetReferralCode(issuer, connect.NewRequest(&v1.GetReferralCodeRequest{}))
		if err != nil || len(code.Msg.Code) != 16 {
			t.Fatalf("code: %v, %v", code, err)
		}
		for _, tc := range []struct {
			name             string
			player           string
			shared, observed bool
		}{
			{"self", firstPlayer, false, true}, {"too old", secondPlayer, false, true}, {"shared IP digest", thirdPlayer, true, true},
			{"missing digest", thirdPlayer, false, false},
		} {
			shared, observed = tc.shared, tc.observed
			if _, err := s.redeemReferral(ctx, tc.player, code.Msg.Code); !errors.Is(err, errIneligible) {
				t.Fatalf("%s: %v", tc.name, err)
			}
		}
		shared, observed = false, true
		ages[secondPlayer] = now
		for _, player := range []string{secondPlayer, thirdPlayer} {
			r, err := s.redeemReferral(ctx, player, code.Msg.Code)
			if err != nil || !r.Redeemed || r.Rewarded {
				t.Fatalf("redeem: %v, %v", r, err)
			}
			if err = s.finishReferral(ctx, player); err != nil {
				t.Fatal(err)
			}
		}
		drain(t, s)
		if len(g) != 0 {
			t.Fatal(g)
		}
		games[secondPlayer], games[thirdPlayer] = int64(cfg.ReferralGames), int64(cfg.ReferralGames)
		shared = true
		if err := s.finishReferral(ctx, secondPlayer); err != nil {
			t.Fatal(err)
		}
		drain(t, s)
		if len(g) != 0 {
			t.Fatal(g)
		}
		shared = false
		for _, player := range []string{secondPlayer, secondPlayer, thirdPlayer} {
			if err := s.finishReferral(ctx, player); err != nil {
				t.Fatal(err)
			}
		}
		drain(t, s)
		if len(g) != 2 {
			t.Fatalf("expected exactly one referral pair, got %v", g)
		}
	})
}
