package main

import (
	"context"
	"crypto/ed25519"
	"io"
	"log/slog"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/assert"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
)

func TestProgressionMatchToWallet(t *testing.T) {
	t.Setenv("NEXUS_WEB_ORIGIN", "")
	t.Setenv("NEXUS_STRIPE_ENABLED", "false")
	t.Setenv("NEXUS_PROGRESSION_ENABLED", "true")
	t.Setenv("NEXUS_PROGRESSION_CONFIG", "")
	t.Setenv("NEXUS_ECONOMY_CONFIG", "")
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	broker, err := server.NewServer(&server.Options{Host: "127.0.0.1", Port: -1, JetStream: true,
		StoreDir: t.TempDir(), NoLog: true, NoSigs: true})
	require(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(5 * time.Second) {
		t.Fatal("broker did not start")
	}
	conn, err := nats.Connect(broker.ClientURL())
	require(t, err)
	t.Cleanup(conn.Close)
	bus, err := cp.NewNATSBus(t.Context(), conn, log)
	require(t, err)

	cfg := cp.DefaultConfig()
	scheme := runtime.NewScheme()
	require(t, api.AddToScheme(scheme))
	catalog := fake.NewClientBuilder().WithScheme(scheme).WithObjects(
		&api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: "official", Namespace: cfg.Namespace},
			Spec: api.MinecraftServerSpec{Kind: api.KindMinigame, GameType: "duels", Settings: map[string]string{"game.mode": "ranked"}}},
		&api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: "custom", Namespace: cfg.Namespace},
			Spec: api.MinecraftServerSpec{Kind: api.KindCustomGame, GameType: "duels", Settings: map[string]string{"game.mode": "ranked"}}},
	).Build()
	control, err := cp.NewService(cfg, cp.NewMemoryStore(), catalog, bus, log)
	require(t, err)
	key, secret, err := ed25519.GenerateKey(nil)
	require(t, err)
	ext, err := configureExtensions(t.Context(), nil, control, key, log)
	require(t, err)
	require(t, ext.configureProgression(t.Context(), nil, catalog, cfg))

	apiServer := httptest.NewServer(ext.handler(control, key, bus.Ready, log))
	t.Cleanup(apiServer.Close)
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 2)
	go func() {
		done <- ext.progression.RunMatches(ctx, conn, ext.progression.eligible, log)
	}()
	go func() { done <- ext.progression.RunOutbox(ctx, bus, log) }()
	t.Cleanup(func() {
		cancel()
		for range 2 {
			select {
			case err := <-done:
				assert.NoError(t, err)
			case <-time.After(5 * time.Second):
				t.Error("progression worker did not stop")
			}
		}
	})

	ref := &v1.PlayerRef{Uuid: "bf1eb995-50de-4954-b890-adab3fce0c3b", Name: "Winner"}
	opponent := &v1.PlayerRef{Uuid: "ed02167c-23bb-43a8-9189-4c8cc47bb8d1", Name: "Opponent"}
	event := &v1.MatchResultEvent{At: timestamppb.Now(), Result: &v1.MatchResult{
		ResultId: "result-1", GameType: "duels", Mode: "ranked", DurationSeconds: 120,
		Participants: []*v1.PlayerRef{ref, opponent}, Winners: []*v1.PlayerRef{ref},
		Stats: map[string]*v1.StatDeltas{ref.Uuid: {Deltas: map[string]int64{"games_played": 1, "wins": 6}}},
	}}
	js, err := jetstream.New(conn)
	require(t, err)
	for _, id := range []string{"official", "official", "custom"} {
		event.ServerId = id
		raw, err := proto.Marshal(event)
		require(t, err)
		_, err = js.Publish(ctx, "nexus.match.result."+id, raw)
		require(t, err)
	}

	profiles := nexusv1connect.NewProgressionServiceClient(apiServer.Client(), apiServer.URL)
	if !assert.Eventually(t, func() bool {
		res, err := profiles.GetProgressionProfile(ctx, connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: ref.Uuid}))
		if err != nil || len(res.Msg.Profile.Games) != 1 || len(res.Msg.Profile.Ranks) != 1 {
			return false
		}
		p := res.Msg.Profile
		return p.Level.TotalXp == 105 && p.Games[0].Lifetime["wins"] == 12 && p.Ranks[0].Matches == 1
	}, 5*time.Second, 25*time.Millisecond) {
		return
	}

	token, err := platform.SignToken(secret, platform.Claims{Role: "lobby", Subject: "server:lobby"})
	require(t, err)
	claim := &v1.ClaimBattlePassRewardRequest{ActorUuid: ref.Uuid, SeasonId: "season-1", Tier: 1,
		Track: v1.BattlePassTrack_BATTLE_PASS_TRACK_FREE}
	res, err := profiles.ClaimBattlePassReward(ctx, authorized(claim, token))
	require(t, err)
	assert.True(t, res.Msg.Tier.FreeClaimed)
	_, err = profiles.ClaimBattlePassReward(ctx, authorized(claim, token))
	require(t, err)
	wallets := nexusv1connect.NewEconomyServiceClient(apiServer.Client(), apiServer.URL)
	assert.Eventually(t, func() bool {
		res, err := wallets.GetWallet(ctx, authorized(&v1.GetWalletRequest{PlayerUuid: ref.Uuid}, token))
		return err == nil && res.Msg.Wallet.Coins == 85 // Level 2 and one free tier reward.
	}, 5*time.Second, 25*time.Millisecond)
}
