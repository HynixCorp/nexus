package main

import (
	"context"
	"crypto/ed25519"
	"io"
	"log/slog"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/assert"
	testify "github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
)

func TestProgressionMatchToWallet(t *testing.T) {
	t.Run("memory", func(t *testing.T) { testProgressionMatchToWallet(t, nil) })
	t.Run("postgres", func(t *testing.T) {
		address := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if address == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		root, err := pgxpool.New(t.Context(), address)
		require(t, err)
		t.Cleanup(root.Close)
		schema := "verified_match_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = root.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require(t, err)
		t.Cleanup(func() {
			_, err := root.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			assert.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(address)
		require(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require(t, err)
		t.Cleanup(pool.Close)
		testProgressionMatchToWallet(t, pool)
	})
}

func testProgressionMatchToWallet(t *testing.T, pool *pgxpool.Pool) {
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
	template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: cfg.Namespace},
		Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels"}}
	makeServer := func(id string, kind api.ServerKind, mode string) *api.MinecraftServer {
		server := &api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: id, Namespace: cfg.Namespace, UID: types.UID(id + "-uid")},
			Spec: api.MinecraftServerSpec{ServerID: id, Kind: kind, GameType: "duels", TemplateRef: "duels",
				Settings: map[string]string{"game.mode": mode}},
			Status: api.MinecraftServerStatus{Phase: api.PhaseReady}}
		if kind == api.KindPersistent {
			server.Spec.Persistence.Mode = api.PersistenceSnapshot
			server.Spec.OwnerUUID = "bf1eb995-50de-4954-b890-adab3fce0c3b"
		}
		return server
	}
	catalog := fake.NewClientBuilder().WithScheme(scheme).WithObjects(template, makeServer("official", api.KindMinigame, "ranked"),
		makeServer("custom", api.KindCustomGame, "casual"), makeServer("persistent", api.KindPersistent, "casual")).Build()
	var store cp.Store = cp.NewMemoryStore()
	if pool != nil {
		store, err = cp.NewPostgresStore(t.Context(), pool)
		require(t, err)
	}
	cfg.OfficialModeration = true
	cfg.GameServerReads = true
	control, err := cp.NewService(cfg, store, catalog, bus, log)
	require(t, err)
	key, secret, err := ed25519.GenerateKey(nil)
	require(t, err)
	control.UseCredentialIssuance(secret, nil)
	ext, err := configureExtensions(t.Context(), pool, control, key, log)
	require(t, err)
	require(t, ext.configureProgression(t.Context(), pool, cfg))

	apiServer := httptest.NewServer(ext.handler(control, key, bus.Ready, log))
	t.Cleanup(apiServer.Close)
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 4)
	go func() { done <- bus.Run(ctx, control, key) }()
	go func() {
		done <- matchresult.Run(ctx, conn, key, "nexus-controlplane-economy", ext.economy.CreditMatch, log)
	}()
	go func() {
		done <- ext.progression.RunMatches(ctx, conn, key, log)
	}()
	go func() { done <- ext.progression.RunOutbox(ctx, bus, log) }()
	t.Cleanup(func() {
		cancel()
		for range 4 {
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
	event := &v1.MatchResultEvent{ServerId: "official", Result: &v1.MatchResult{
		ResultId: "result-1", GameType: "duels", Mode: "ranked", DurationSeconds: 120,
		Participants: []*v1.PlayerRef{ref, opponent}, Winners: []*v1.PlayerRef{ref},
		Stats: map[string]*v1.StatDeltas{ref.Uuid: {Deltas: map[string]int64{"games_played": 1, "wins": 1}}},
	}}
	js, err := jetstream.New(conn)
	require(t, err)
	kv, err := js.KeyValue(ctx, "nexus_players")
	require(t, err)
	for _, player := range []*v1.PlayerRef{ref, opponent} {
		raw, err := proto.Marshal(&v1.PlayerLocation{Player: player, ProxyId: "edge", ServerId: "official"})
		require(t, err)
		_, err = kv.Put(ctx, player.Uuid, raw)
		require(t, err)
	}
	testify.Eventually(t, func() bool { return bus.Ready() && bus.PlayerServer(opponent.Uuid) == "official" },
		5*time.Second, 10*time.Millisecond)
	event.At = timestamppb.Now()
	// The second participant left the arena before the result reached the control plane.
	require(t, kv.Delete(ctx, opponent.Uuid))
	testify.Eventually(t, func() bool { return bus.PlayerServer(opponent.Uuid) == "" }, 5*time.Second, 10*time.Millisecond)
	raw, err := proto.Marshal(event)
	require(t, err)
	_, err = js.Publish(ctx, "nexus.match.result", raw)
	require(t, err)
	_, err = js.Publish(ctx, matchresult.Prefix+"official", raw)
	require(t, err)
	report := connect.NewClient[v1.MatchResultEvent, v1.ReportMatchResultResponse](apiServer.Client(), apiServer.URL+matchresult.Procedure)
	send := func(id string, event *v1.MatchResultEvent) error {
		token, err := platform.SignToken(secret, platform.Claims{Role: "server", Subject: "server:" + id,
			ServerUID: id + "-uid", ExpiresAt: time.Now().Add(time.Minute).Unix()})
		require(t, err)
		_, err = report.CallUnary(ctx, authorized(event, token))
		return err
	}
	testify.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(send("custom", event)))
	bad := proto.CloneOf(event)
	bad.At = timestamppb.New(time.Now().Add(-3 * time.Minute))
	testify.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(send("official", bad)))
	bad = proto.CloneOf(event)
	bad.Result.Participants[1].Uuid = "be48af24-6ebf-4a8a-b0f2-9ec1ec8a186c"
	testify.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(send("official", bad)))
	bad = proto.CloneOf(event)
	bad.Result.Stats["be48af24-6ebf-4a8a-b0f2-9ec1ec8a186c"] = &v1.StatDeltas{Deltas: map[string]int64{"wins": 200}}
	testify.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(send("official", bad)))
	for _, id := range []string{"custom", "persistent"} {
		bad = proto.CloneOf(event)
		bad.ServerId, bad.Result.Mode = id, "casual"
		require(t, send(id, bad))
	}
	stream, err := js.Stream(ctx, matchresult.Stream)
	require(t, err)
	info, err := stream.Info(ctx)
	require(t, err)
	testify.Equal(t, uint64(1), info.State.Msgs, "only the injected unsigned result should exist")
	for range 2 {
		require(t, send("official", event))
	}
	testify.Eventually(t, func() bool {
		count, err := control.VerifiedGamesPlayed(ctx, ref.Uuid)
		return err == nil && count == 1
	}, 5*time.Second, 25*time.Millisecond)

	profiles := nexusv1connect.NewProgressionServiceClient(apiServer.Client(), apiServer.URL)
	if !assert.Eventually(t, func() bool {
		res, err := profiles.GetProgressionProfile(ctx, connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: ref.Uuid}))
		if err != nil || len(res.Msg.Profile.Games) != 1 || len(res.Msg.Profile.Ranks) != 1 {
			return false
		}
		p := res.Msg.Profile
		// Duels awards 15 XP for the match and 15 for the single win.
		return p.Level.TotalXp == 30 && p.Games[0].Lifetime["wins"] == 1 && p.Ranks[0].Matches == 1
	}, 5*time.Second, 25*time.Millisecond) {
		return
	}
	// Reach level 2 and the first pass tier without inflating the match's win count.
	adminToken, err := platform.SignToken(secret, platform.Claims{Role: "admin", Subject: "admin:test"})
	require(t, err)
	_, err = profiles.GrantProgressionXp(ctx, authorized(&v1.GrantProgressionXpRequest{
		PlayerUuid: ref.Uuid, Xp: 75, IdempotencyKey: "fixture-level-2", Reason: "fixture",
	}, adminToken))
	require(t, err)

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
		return err == nil && res.Msg.Wallet.Coins == 120 // Match coins, level 2 and one free tier reward.
	}, 5*time.Second, 25*time.Millisecond)

	_, err = profiles.SetProgressionPrivacy(ctx, authorized(&v1.SetProgressionPrivacyRequest{ActorUuid: ref.Uuid, Private: true}, token))
	require(t, err)
	raw, err = proto.Marshal(&v1.PlayerLocation{Player: ref, ProxyId: "edge", ServerId: "persistent"})
	require(t, err)
	_, err = kv.Put(ctx, ref.Uuid, raw)
	require(t, err)
	testify.Eventually(t, func() bool { return bus.PlayerServer(ref.Uuid) == "persistent" }, 5*time.Second, 10*time.Millisecond)
	worldToken, err := platform.SignToken(secret, platform.Claims{Role: "server", Subject: "server:persistent",
		ServerUID: "persistent-uid", ExpiresAt: time.Now().Add(time.Minute).Unix()})
	require(t, err)
	_, err = profiles.GetProgressionProfile(ctx, authorized(&v1.GetProgressionProfileRequest{
		ActorUuid: ref.Uuid, PlayerUuid: ref.Uuid,
	}, worldToken))
	testify.Equal(t, connect.CodeNotFound, connect.CodeOf(err))
}
