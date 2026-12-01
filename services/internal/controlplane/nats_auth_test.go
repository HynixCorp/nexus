package controlplane

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/internal/platform/workload"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/nats-io/nkeys"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// calloutKeys are the broker-facing public keys and the control plane's seeds.
type calloutKeys struct {
	issuer, xkey string
	signingSeed  []byte
	curveSeed    []byte
}

func newCalloutKeys(t *testing.T) calloutKeys {
	t.Helper()
	account, err := nkeys.CreateAccount()
	must(t, err)
	curve, err := nkeys.CreateCurveKeys()
	must(t, err)
	var keys calloutKeys
	keys.issuer, err = account.PublicKey()
	must(t, err)
	keys.xkey, err = curve.PublicKey()
	must(t, err)
	keys.signingSeed, err = account.Seed()
	must(t, err)
	keys.curveSeed, err = curve.Seed()
	must(t, err)
	return keys
}

// TestPerServerNATSCredentials runs against a broker configured like the chart's
// per-server mode, without needing Helm.
func TestPerServerNATSCredentials(t *testing.T) {
	t.Parallel()
	keys := newCalloutKeys(t)
	config := fmt.Sprintf(`
jetstream {}
authorization {
  timeout: 4s
  auth_callout { issuer: %q, xkey: %q, auth_users: [controlplane, proxy] }
  users: [
    { user: controlplane, password: "test-controlplane", permissions: {
        publish: { allow: ["nexus.>", "$JS.API.>", "$JS.FC.>", "$JS.ACK.>", "$KV.nexus_servers.>", "$KV.nexus_players.>", "$SYS._INBOX.>"] },
        subscribe: { allow: ["nexus.>", "_INBOX.>", "$SYS.REQ.USER.AUTH"] } } },
    { user: proxy, password: "test-proxy", permissions: {
        publish: { allow: ["nexus.player.assign"] }, subscribe: { allow: ["nexus.player.assign", "_INBOX.>"] } } }
  ]
}`, keys.issuer, keys.xkey)
	exercisePerServerNATS(t, config, keys)
}

// TestChartPerServerNATS renders the chart's per-server mode and runs the same
// scenario against the broker configuration it ships.
func TestChartPerServerNATS(t *testing.T) {
	keys := newCalloutKeys(t)
	chart := filepath.Join("..", "..", "..", "deploy", "helm", "nexus")
	manifest := renderChart(t, "-f", filepath.Join(chart, "values-dev.yaml"), "--set", "auth.paperModeration=true",
		"--set", "nats.perServer.enabled=true", "--set", "nats.perServer.issuer="+keys.issuer,
		"--set", "nats.perServer.xkey="+keys.xkey)
	t.Setenv("NATS_CONTROLPLANE_PASSWORD", "test-controlplane")
	t.Setenv("NATS_PROXY_PASSWORD", "test-proxy")
	exercisePerServerNATS(t, renderedNATSConfig(t, manifest), keys)
}

// workloadConn is a broker connection made the way a pod's agent or Paper makes it.
type workloadConn struct {
	*nats.Conn
	violations chan error
}

func exercisePerServerNATS(t *testing.T, config string, keys calloutKeys) {
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	dir := t.TempDir()
	path := filepath.Join(dir, "nats.conf")
	must(t, os.WriteFile(path, []byte(config), 0600))
	opts, err := server.ProcessConfigFile(path)
	must(t, err)
	opts.Host, opts.Port, opts.HTTPPort = "127.0.0.1", -1, -1
	opts.StoreDir, opts.NoLog, opts.NoSigs = dir, true, true
	broker, err := server.NewServer(opts)
	must(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(3 * time.Second) {
		t.Fatal("embedded broker did not start")
	}

	lobby := credentialServer("lobby-1", api.KindLobby, api.PersistenceEphemeral)
	gameA := credentialServer("game-a", api.KindMinigame, api.PersistenceEphemeral)
	gameB := credentialServer("game-b", api.KindMinigame, api.PersistenceEphemeral)
	limbo := credentialServer("limbo-1", api.KindLimbo, api.PersistenceEphemeral)
	s, _ := testService(t, lobby, gameA, gameB, limbo)
	auth, err := NewNATSAuth(broker.ClientURL(), "$G", keys.signingSeed, keys.curveSeed)
	must(t, err)
	t.Cleanup(auth.Close)
	s.UseCredentialIssuance(nil, nil)
	t.Cleanup(s.credentials.queue.ShutDown)
	s.UseNATSAuth(auth)
	urls := map[string]string{}
	for _, cr := range []*api.MinecraftServer{lobby, gameA, gameB, limbo} {
		must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(cr)))
		var secret core.Secret
		must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-nats-server-" + cr.Name}, &secret))
		assertSecretOwner(t, &secret, cr)
		urls[cr.Name] = string(secret.Data["NEXUS_NATS_URL"])
		must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(cr)))
		must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: secret.Name}, &secret))
		if urls[cr.Name] != string(secret.Data["NEXUS_NATS_URL"]) || !strings.Contains(urls[cr.Name], "://nexus-server-"+cr.Name+":") {
			t.Fatalf("broker URL for %s is not a stable per-server login", cr.Name)
		}
	}

	control, err := nats.Connect(broker.ClientURL(), nats.UserInfo("controlplane", "test-controlplane"))
	must(t, err)
	t.Cleanup(control.Close)
	// Without the callout service the broker admits no workload.
	if conn, err := nats.Connect(urls["game-a"], nats.Timeout(6*time.Second)); err == nil {
		conn.Close()
		t.Fatal("broker admitted a workload without an authorization service")
	}
	stopAuth, err := s.StartNATSAuth(ctx, control)
	must(t, err)
	t.Cleanup(stopAuth)
	bus, err := NewNATSBus(ctx, control, quietLogger())
	must(t, err)
	s.bus = bus
	busCtx, stopBus := context.WithCancel(ctx)
	busDone := make(chan error, 1)
	go func() { busDone <- bus.Run(busCtx, s) }()
	defer func() { stopBus(); must(t, <-busDone) }()
	eventually(t, ctx, "KV watcher ready", bus.Ready)

	connect := func(id string) workloadConn {
		t.Helper()
		violations := make(chan error, 32)
		conn, err := nats.Connect(urls[id], nats.CustomInboxPrefix(workload.NATSInboxPrefix(id)),
			nats.ErrorHandler(func(_ *nats.Conn, _ *nats.Subscription, err error) { violations <- err }))
		if err != nil {
			t.Fatalf("connect as %s: %v", id, err)
		}
		t.Cleanup(conn.Close)
		return workloadConn{conn, violations}
	}
	// denied runs a broker operation and requires the permission error naming its subject.
	denied := func(conn workloadConn, kind, subject string, operation func() error) {
		t.Helper()
		must(t, operation())
		must(t, conn.FlushWithContext(ctx))
		select {
		case err := <-conn.violations:
			message := strings.ToLower(err.Error())
			if !strings.Contains(message, "permissions violation for "+kind) || !strings.Contains(message, strings.ToLower(subject)) {
				t.Fatalf("unexpected broker error for %s %s: %v", kind, subject, err)
			}
		case <-ctx.Done():
			t.Fatalf("broker allowed %s on %s", kind, subject)
		}
	}
	deniedPublish := func(conn workloadConn, subject string) {
		t.Helper()
		denied(conn, "publish", subject, func() error { return conn.Publish(subject, []byte("forged")) })
	}
	deniedSubscribe := func(conn workloadConn, subject string) {
		t.Helper()
		denied(conn, "subscription", subject, func() error {
			_, err := conn.SubscribeSync(subject)
			return err
		})
	}
	rejected := func(description, url string) {
		t.Helper()
		if conn, err := nats.Connect(url, nats.Timeout(6*time.Second)); err == nil {
			conn.Close()
			t.Fatalf("broker admitted %s", description)
		}
	}

	// A game server writes its own heartbeat, KV key and results.
	game := connect("game-a")
	heartbeats, err := control.SubscribeSync("nexus.server.heartbeat.*")
	must(t, err)
	must(t, control.FlushWithContext(ctx))
	gameJS, err := jetstream.New(game.Conn)
	must(t, err)
	servers, err := gameJS.KeyValue(ctx, serverBucket)
	must(t, err)
	live := heartbeat("game-a", "skywars-solo", "", false, waiting, 0, 8)
	raw, err := proto.Marshal(live.Event)
	must(t, err)
	_, err = servers.Put(ctx, "game-a", raw)
	must(t, err)
	must(t, game.Publish("nexus.server.heartbeat.game-a", raw))
	if message, err := heartbeats.NextMsgWithContext(ctx); err != nil || message.Subject != "nexus.server.heartbeat.game-a" {
		t.Fatalf("own heartbeat was not delivered: %v", err)
	}
	eventually(t, ctx, "own heartbeat in the server directory", func() bool {
		live := bus.Servers()
		return len(live) == 1 && live[0].Event.ServerId == "game-a"
	})

	// It cannot speak for another server, on any channel.
	deniedPublish(game, "nexus.server.heartbeat.game-b")
	deniedPublish(game, "$KV.nexus_servers.game-b")
	deniedPublish(game, matchSubject+".game-b")
	deniedPublish(game, matchSubject)
	deniedPublish(game, assignmentSubject)
	deniedPublish(game, "$KV.nexus_players."+ownerID)
	deniedPublish(game, "$JS.API.STREAM.DELETE.KV_nexus_servers")
	short, cancelShort := context.WithTimeout(ctx, 500*time.Millisecond)
	_, err = servers.Put(short, "game-b", raw)
	cancelShort()
	if err == nil {
		t.Fatal("a game server wrote another server's KV key")
	}
	<-game.violations
	if _, err := bus.kv.Get(ctx, "game-b"); err == nil {
		t.Fatal("the forged KV key was stored")
	}
	// Nor can it read other servers' replies or events it has no part in.
	deniedSubscribe(game, "_INBOX.>")
	deniedSubscribe(game, workload.NATSInboxPrefix("game-b")+".>")
	deniedSubscribe(game, assignmentSubject)
	deniedSubscribe(game, punishmentSubject)
	deniedSubscribe(game, "nexus.server.heartbeat.*")

	// Results are stored under the server's own subject, and the payload must agree with it.
	proxy := asRole(ctx, "proxy", "proxy:*")
	_, err = s.TouchProfile(proxy, connectRequest(&v1.TouchProfileRequest{
		Player: &v1.PlayerRef{Uuid: ownerID, Name: "First"}, ProxyId: "edge-1",
	}))
	must(t, err)
	for id, kills := range map[string]int64{"game-a": 4, "game-b": 100} {
		payload, err := proto.Marshal(&v1.MatchResultEvent{ServerId: id, At: timestamppb.Now(), Result: &v1.MatchResult{
			ResultId: "result-" + id, GameType: "skywars", Mode: "solo",
			Stats: map[string]*v1.StatDeltas{ownerID: {Deltas: map[string]int64{"kills": kills}}},
		}})
		must(t, err)
		ack, err := gameJS.Publish(ctx, matchSubject+".game-a", payload)
		if err != nil || ack.Stream != "NEXUS_MATCH_RESULTS" {
			t.Fatalf("own result was not acknowledged by the stream: %v, %v", ack, err)
		}
	}
	eventually(t, ctx, "results consumed", func() bool {
		state, err := bus.consumer.Info(ctx)
		return err == nil && state.AckFloor.Stream >= 2 && state.NumAckPending == 0
	})
	stats, err := s.GetStats(proxy, connectRequest(&v1.GetStatsRequest{Uuid: ownerID, GameType: "skywars"}))
	must(t, err)
	if entries := stats.Msg.Stats.Stats; len(entries) != 1 || entries[0].Key != "kills" || entries[0].Value != 4 {
		t.Fatalf("a result naming another server was ingested: %v", stats.Msg)
	}

	// A replica whose informer cache is not ready yet authorizes from the API instead.
	ready := s.catalog
	s.catalog = unsyncedCatalog{}
	connect("game-a").Close()
	s.catalog = ready

	// A lobby reads the directory and assignments but still writes only its own key.
	hub := connect("lobby-1")
	hubJS, err := jetstream.New(hub.Conn)
	must(t, err)
	directory, err := hubJS.KeyValue(ctx, serverBucket)
	must(t, err)
	watch, err := directory.WatchAll(ctx)
	must(t, err)
	select {
	case entry := <-watch.Updates():
		if entry == nil || entry.Key() != "game-a" {
			t.Fatalf("lobby watch did not deliver the directory: %v", entry)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	must(t, watch.Stop())
	_, err = directory.Put(ctx, "lobby-1", raw)
	must(t, err)
	assignments, err := hub.SubscribeSync(assignmentSubject)
	must(t, err)
	must(t, hub.FlushWithContext(ctx))
	must(t, bus.Publish(ctx, assignmentSubject, []byte("assignment")))
	_, err = assignments.NextMsgWithContext(ctx)
	must(t, err)
	deniedPublish(hub, assignmentSubject)
	deniedPublish(hub, "$KV.nexus_servers.game-a")
	deniedPublish(hub, "nexus.server.heartbeat.game-a")
	deniedSubscribe(hub, punishmentSubject)
	select {
	case err := <-hub.violations:
		t.Fatalf("lobby grant is missing a permission: %v", err)
	default:
	}

	// Logins are bound to the server's own Secret.
	password := func(id string) string { return auth.password(id, []byte(urls[id])) }
	endpoint := strings.TrimPrefix(broker.ClientURL(), "nats://")
	rejected("a wrong password", "nats://nexus-server-game-a:wrong@"+endpoint)
	rejected("another server's password", "nats://nexus-server-game-b:"+password("game-a")+"@"+endpoint)
	rejected("an unknown server", "nats://nexus-server-ghost:"+password("game-a")+"@"+endpoint)
	rejected("a retired static role", "nats://agent:test-agent@"+endpoint)
	rejected("an anonymous client", broker.ClientURL())

	// Moderation-enabled Paper workloads additionally receive punishment and report events.
	s.config.PaperModeration = true
	moderated := connect("game-b")
	punishments, err := moderated.SubscribeSync(punishmentSubject)
	must(t, err)
	_, err = moderated.SubscribeSync(reportSubject)
	must(t, err)
	must(t, moderated.FlushWithContext(ctx))
	must(t, bus.Publish(ctx, punishmentSubject, []byte("mute")))
	if _, err := punishments.NextMsgWithContext(ctx); err != nil {
		t.Fatalf("moderation event did not reach an enabled game server: %v", err)
	}
	deniedSubscribe(moderated, "nexus.moderation.staff-chat")
	deniedPublish(moderated, punishmentSubject)
	deniedSubscribe(connect("limbo-1"), punishmentSubject)
	select {
	case err := <-moderated.violations:
		t.Fatalf("moderation grant is missing a permission: %v", err)
	default:
	}

	// Deleting the server or its Secret ends its access, including a live
	// connection once its grant expires.
	auth.connectionTTL = time.Second
	expiring := connect("game-b")
	must(t, s.kube.Delete(ctx, &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: "nexus-nats-server-game-b", Namespace: "nexus"}}))
	rejected("a server whose Secret was deleted", urls["game-b"])
	eventually(t, ctx, "live connection ended after its grant expired", func() bool { return !expiring.IsConnected() })
	must(t, s.kube.Delete(ctx, kubeServer(t, s, "game-a")))
	rejected("a deleted server", urls["game-a"])
}

func connectRequest[T any](message *T) *connect.Request[T] { return connect.NewRequest(message) }

// unsyncedCatalog behaves like an informer cache that has not synchronized.
type unsyncedCatalog struct{ client.Reader }

func (unsyncedCatalog) Get(ctx context.Context, _ client.ObjectKey, _ client.Object, _ ...client.GetOption) error {
	<-ctx.Done()
	return ctx.Err()
}
