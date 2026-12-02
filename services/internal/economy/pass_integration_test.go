package economy

import (
	"context"
	"crypto/ed25519"
	"log/slog"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type passRewardAdapter struct{ *Service }

func (e passRewardAdapter) GrantProgressionReward(ctx context.Context, player, key, reason string, reward progression.Reward) error {
	return e.Grant(ctx, GrantRequest{PlayerUUID: player, Source: "progression", IdempotencyKey: key, Reason: reason,
		Coins: reward.Coins, Gems: reward.Gems, ItemIDs: reward.Items})
}

type discardNotifications struct{}

func (discardNotifications) Publish(context.Context, string, []byte) error { return nil }

func TestProgressionPremiumClaimThenRefund(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		paid := reservePayment(t, s, "season-1-premium", "claim")
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		cfg, err := progression.LoadConfig("")
		require.NoError(t, err)
		cfg.Pass = []progression.TierRule{{XP: 1, Premium: progression.Reward{Coins: 70, Items: []string{"petal-pop"}}}}
		ps := progression.NewMemoryStore()
		if pg, ok := store.(*PostgresStore); ok {
			ps, err = progression.NewPostgresStore(ctx, pg.pool)
			require.NoError(t, err)
		}
		progress, err := progression.New(ctx, ps, cfg, passRewardAdapter{s})
		require.NoError(t, err)
		require.NoError(t, progress.Ingest(ctx, &v1.MatchResultEvent{
			ServerId: "duels-a", At: timestamppb.Now(), Result: &v1.MatchResult{
				ResultId: "premium-progress", GameType: "duels", Mode: "casual", DurationSeconds: 60,
				Participants: []*v1.PlayerRef{{Uuid: alice}, {Uuid: bob}}, Winners: []*v1.PlayerRef{{Uuid: alice}},
				Stats: map[string]*v1.StatDeltas{alice: {Deltas: map[string]int64{"games_played": 1, "wins": 1}}},
			},
		}, true))
		public, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		_, handler := progress.Handler(public, nil, false, nil)
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		token, err := platform.SignToken(private, platform.Claims{Role: "proxy", Subject: "proxy:test"})
		require.NoError(t, err)
		client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
		claim := connect.NewRequest(&v1.ClaimBattlePassRewardRequest{ActorUuid: alice, SeasonId: "season-1", Tier: 1,
			Track: v1.BattlePassTrack_BATTLE_PASS_TRACK_PREMIUM})
		claim.Header().Set("Authorization", "Bearer "+token)
		res, err := client.ClaimBattlePassReward(ctx, claim)
		require.NoError(t, err)
		require.True(t, res.Msg.Tier.PremiumClaimed)

		worker, stop := context.WithCancel(ctx)
		finished := make(chan error, 1)
		go func() { finished <- progress.RunOutbox(worker, discardNotifications{}, slog.Default()) }()
		t.Cleanup(func() {
			stop()
			require.NoError(t, <-finished)
		})
		require.Eventually(t, func() bool {
			a, err := store.read(ctx, alice)
			if err != nil {
				return false
			}
			_, received := a.Items["petal-pop"]
			return received && a.Coins >= 70
		}, 5*time.Second, 10*time.Millisecond)
		before, err := store.read(ctx, alice)
		require.NoError(t, err)
		paid.Refunded = paid.Amount
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		after, err := store.read(ctx, alice)
		require.NoError(t, err)
		require.NotContains(t, after.Items, "petal-pop")
		require.Equal(t, before.Coins-70, after.Coins)
		require.Empty(t, after.Entitlements)
	})
}
