package controlplane

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/nats-io/nkeys"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	apps "k8s.io/api/apps/v1"
	core "k8s.io/api/core/v1"
	networking "k8s.io/api/networking/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/util/yaml"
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
system_account: NEXUS_SYS
accounts {
  NEXUS_SYS { users: [{ user: nexus-revoker, password: "test-controlplane" }] }
}
authorization {
  timeout: 4s
  auth_callout { issuer: %q, xkey: %q, auth_users: [controlplane, proxy, nexus-revoker] }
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
	checkChartNATSIngress(t, manifest)
	exercisePerServerNATS(t, renderedNATSConfig(t, manifest), keys)
}

func checkChartNATSIngress(t *testing.T, manifest string) {
	t.Helper()
	file, err := os.Open(manifest)
	must(t, err)
	defer file.Close()
	decoder := yaml.NewYAMLOrJSONDecoder(file, 4096)
	var replicated, protected bool
	for {
		var object struct {
			Kind     string            `json:"kind"`
			Metadata metav1.ObjectMeta `json:"metadata"`
			Spec     json.RawMessage   `json:"spec"`
		}
		if err := decoder.Decode(&object); errors.Is(err, io.EOF) {
			break
		} else {
			must(t, err)
		}
		if object.Kind == "Deployment" && strings.HasSuffix(object.Metadata.Name, "-controlplane") {
			var spec apps.DeploymentSpec
			must(t, json.Unmarshal(object.Spec, &spec))
			if spec.Replicas == nil || *spec.Replicas < 2 {
				t.Fatal("per-server NATS needs at least two control-plane replicas")
			}
			replicated = true
		}
		if object.Kind == "NetworkPolicy" && strings.HasSuffix(object.Metadata.Name, "-nats") {
			var spec networking.NetworkPolicySpec
			must(t, json.Unmarshal(object.Spec, &spec))
			for _, rule := range spec.Ingress {
				for _, port := range rule.Ports {
					if port.Port != nil && port.Port.IntValue() == 4222 {
						if len(rule.From) != 3 {
							t.Fatalf("expected control plane, proxy and game peers for TCP 4222: %+v", rule.From)
						}
						for _, peer := range rule.From {
							if peer.PodSelector == nil || peer.NamespaceSelector != nil || peer.IPBlock != nil {
								t.Fatalf("expected release-namespace pod selectors for TCP 4222: %+v", peer)
							}
						}
						protected = true
					}
				}
			}
		}
	}
	if !replicated || !protected {
		t.Fatal("rendered chart lacks the control-plane deployment or bundled NATS ingress policy")
	}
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
	opts.Websocket.Host, opts.Websocket.Port, opts.Websocket.NoTLS = "::1", -1, true
	opts.StoreDir, opts.NoLog, opts.NoSigs = dir, true, true
	broker, err := server.NewServer(opts)
	must(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(3 * time.Second) {
		t.Fatal("embedded broker did not start")
	}
	ipv4 := broker.ClientURL()
	monitor, err := broker.Varz(nil)
	must(t, err)
	ipv6 := fmt.Sprintf("ws://[::1]:%d", monitor.Websocket.Port)

	lobby := credentialServer("lobby-1", api.KindLobby, api.PersistenceEphemeral)
	gameA := credentialServer("game-a", api.KindMinigame, api.PersistenceEphemeral)
	gameB := credentialServer("game-b", api.KindMinigame, api.PersistenceEphemeral)
	gameA.Spec.Fleet, gameB.Spec.Fleet = "skywars-solo", "skywars-solo"
	arena := credentialServer("cup-moderation", api.KindMinigame, api.PersistenceEphemeral)
	arena.Annotations = map[string]string{managedAnnotation: "true"}
	arena.Spec.Settings = map[string]string{tournamentArenaSetting: arena.Name}
	custom := credentialServer("custom-1", api.KindCustomGame, api.PersistenceEphemeral)
	custom.Spec.OwnerUUID = ownerID
	limbo := credentialServer("limbo-1", api.KindLimbo, api.PersistenceEphemeral)
	s, _ := testService(t, lobby, gameA, gameB, limbo, arena, custom)
	s.config.OfficialModeration = false
	auth, err := NewNATSAuth(ipv4, "$G", keys.signingSeed, keys.curveSeed)
	must(t, err)
	t.Cleanup(auth.Close)
	s.UseCredentialIssuance(nil, nil)
	t.Cleanup(s.credentials.queue.ShutDown)
	s.UseNATSAuth(auth)
	urls := map[string]string{}
	// An upgrade labels an existing credential without changing its password.
	legacyURL := auth.issueURL(gameA.Name, nil)
	legacy := &core.Secret{ObjectMeta: metav1.ObjectMeta{
		Namespace: gameA.Namespace, Name: workload.NATSSecretPrefix + gameA.Name,
		OwnerReferences: []metav1.OwnerReference{{
			APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: gameA.Name, UID: gameA.UID,
		}},
	}, Data: map[string][]byte{workload.NATSURLKey: legacyURL}}
	must(t, s.kube.Create(ctx, legacy))
	for _, cr := range []*api.MinecraftServer{lobby, gameA, gameB, limbo, arena, custom} {
		must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(cr)))
		var secret core.Secret
		must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-nats-server-" + cr.Name}, &secret))
		assertSecretOwner(t, &secret, cr)
		if secret.Labels[NATSWorkloadSecretLabel] != "true" || !validNATSSecret(cr, &secret) {
			t.Fatalf("broker Secret for %s is missing its selector label or generation", cr.Name)
		}
		urls[cr.Name] = string(secret.Data["NEXUS_NATS_URL"])
		must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(cr)))
		must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: secret.Name}, &secret))
		if urls[cr.Name] != string(secret.Data["NEXUS_NATS_URL"]) || !strings.Contains(urls[cr.Name], "://nexus-server-"+cr.Name+":") {
			t.Fatalf("broker URL for %s is not a stable per-server login", cr.Name)
		}
	}
	if urls[gameA.Name] != string(legacyURL) {
		t.Fatal("backfilling the legacy Secret changed its password")
	}

	control, err := nats.Connect(ipv4, nats.UserInfo("controlplane", "test-controlplane"))
	must(t, err)
	t.Cleanup(control.Close)
	system, err := nats.Connect(ipv4, nats.UserInfo("nexus-revoker", "test-controlplane"))
	must(t, err)
	t.Cleanup(system.Close)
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
	go func() { busDone <- bus.Run(busCtx, s, nil) }()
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
	deniedPublish(game, "nexus.match.verified.game-a")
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
	// Role changes reach every workload so Paper can refresh permission bundles.
	roleChanges, err := game.SubscribeSync(playerRolesSubject)
	must(t, err)
	must(t, game.FlushWithContext(ctx))
	must(t, bus.Publish(ctx, playerRolesSubject, []byte("roles")))
	if _, err := roleChanges.NextMsgWithContext(ctx); err != nil {
		t.Fatalf("role change did not reach a workload: %v", err)
	}
	deniedPublish(game, playerRolesSubject)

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
	stats, err := s.GetStats(proxy, connectRequest(&v1.GetStatsRequest{Uuid: ownerID, GameType: "skywars"}))
	must(t, err)
	if len(stats.Msg.Stats.Stats) != 0 {
		t.Fatalf("an unsigned result was ingested: %v", stats.Msg)
	}

	// Compress the old hour-long grant to one second and let the embedded
	// broker expire it during the outage. A default grant stays connected.
	stopAuth()
	auth.connectionTTL = time.Second
	stopAuth, err = s.StartNATSAuth(ctx, control)
	must(t, err)
	old, err := nats.Connect(urls["game-a"], nats.NoReconnect(),
		nats.ErrorHandler(func(*nats.Conn, *nats.Subscription, error) {}))
	must(t, err)
	t.Cleanup(old.Close)
	stopAuth()
	eventually(t, ctx, "old short grant expired during the outage", old.IsClosed)
	must(t, game.Publish("nexus.server.heartbeat.game-a", raw))
	_, err = heartbeats.NextMsgWithContext(ctx)
	must(t, err)
	auth.connectionTTL = DefaultNATSConnectionTTL
	stopAuth, err = s.StartNATSAuth(ctx, control)
	must(t, err)
	t.Cleanup(stopAuth)
	connect("game-a").Close()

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
	endpoint := strings.TrimPrefix(ipv4, "nats://")
	rejected("a wrong password", "nats://nexus-server-game-a:wrong@"+endpoint)
	rejected("another server's password", "nats://nexus-server-game-b:"+password("game-a")+"@"+endpoint)
	rejected("an unknown server", "nats://nexus-server-ghost:"+password("game-a")+"@"+endpoint)
	rejected("a retired static role", "nats://agent:test-agent@"+endpoint)
	rejected("an anonymous client", ipv4)

	// Moderation-enabled Paper workloads additionally receive punishment and report events.
	deniedSubscribe(connect(arena.Name), punishmentSubject)
	stopAuth()
	s.config.OfficialModeration = true
	stopAuth, err = s.StartNATSAuth(ctx, control)
	must(t, err)
	t.Cleanup(stopAuth)
	hub.Close()
	hub = connect(lobby.Name) // The enabled moderation policy now gives the lobby a new grant.
	moderated := connect(arena.Name)
	for _, subject := range []string{punishmentSubject, reportSubject} {
		subscription, err := moderated.SubscribeSync(subject)
		must(t, err)
		must(t, moderated.FlushWithContext(ctx))
		must(t, bus.Publish(ctx, subject, []byte("event")))
		if _, err := subscription.NextMsgWithContext(ctx); err != nil {
			t.Fatalf("%s did not reach a tournament arena: %v", subject, err)
		}
	}
	deniedSubscribe(moderated, "nexus.moderation.staff-chat")
	deniedPublish(moderated, punishmentSubject)
	deniedSubscribe(connect("limbo-1"), punishmentSubject)
	hosted := connect(custom.Name)
	deniedSubscribe(hosted, punishmentSubject)
	deniedSubscribe(hosted, reportSubject)
	select {
	case err := <-moderated.violations:
		t.Fatalf("moderation grant is missing a permission: %v", err)
	default:
	}

	// The revoker can distinguish a rotated password from its replacement.
	cr := kubeServer(t, s, "game-b")
	prior := connect(cr.Name)
	priorURL := urls["game-b"]
	cr.Annotations = map[string]string{tokenGeneration: "2"}
	must(t, s.kube.Update(ctx, cr))
	must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(cr)))
	var rotated core.Secret
	must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-nats-server-game-b"}, &rotated))
	urls["game-b"] = string(rotated.Data[workload.NATSURLKey])
	if urls["game-b"] == priorURL {
		t.Fatal("token generation change did not rotate the NATS password")
	}
	rejected("the previous credential", priorURL)
	current := connect("game-b")
	must(t, s.revokeNATSGrants(ctx, system))
	eventually(t, ctx, "rotated grant revoked", func() bool { return !prior.IsConnected() })
	must(t, current.FlushWithContext(ctx))
	must(t, moderated.FlushWithContext(ctx))

	// Removing a Secret or server and hibernating a world revoke live grants.
	must(t, s.kube.Delete(ctx, &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: "nexus-nats-server-game-b", Namespace: "nexus"}}))
	rejected("a server whose Secret was deleted", urls["game-b"])
	cr = kubeServer(t, s, "limbo-1")
	dormant := connect(cr.Name)
	cr.Status.Phase = api.PhaseHibernated
	must(t, s.kube.Status().Update(ctx, cr))
	rejected("a hibernated server", urls[cr.Name])
	must(t, s.kube.Delete(ctx, kubeServer(t, s, "game-a")))
	rejected("a deleted server", urls["game-a"])
	must(t, s.revokeNATSGrants(ctx, system))
	eventually(t, ctx, "stale grants disconnected", func() bool {
		return !current.IsConnected() && !game.IsConnected() && !dormant.IsConnected()
	})
	cr = kubeServer(t, s, "limbo-1")
	cr.Status.Phase = api.PhaseTerminated
	must(t, s.kube.Status().Update(ctx, cr))
	rejected("a terminated server", urls[cr.Name])
	must(t, hub.FlushWithContext(ctx))
	exerciseNATSLoginIsolation(t, ctx, urls["lobby-1"], ipv6)
}

func connectRequest[T any](message *T) *connect.Request[T] { return connect.NewRequest(message) }

func exerciseNATSLoginIsolation(t *testing.T, ctx context.Context, floodURL, otherIP string) {
	t.Helper()
	deadline, cancel := context.WithTimeout(ctx, 600*time.Millisecond)
	defer cancel()
	var workers sync.WaitGroup
	var denied atomic.Int64
	for range 32 {
		workers.Go(func() {
			for deadline.Err() == nil {
				conn, err := nats.Connect(floodURL, nats.Timeout(500*time.Millisecond))
				if err != nil {
					denied.Add(1)
				} else {
					conn.Close()
				}
			}
		})
	}
	defer workers.Wait()
	eventually(t, ctx, "valid logins from a single IP were throttled", func() bool { return denied.Load() > 0 })
	u, err := url.Parse(floodURL)
	must(t, err)
	password, _ := u.User.Password()
	started := time.Now()
	legit, err := nats.Connect(otherIP, nats.UserInfo(u.User.Username(), password), nats.Timeout(3900*time.Millisecond))
	if err != nil {
		t.Fatalf("a separate IP could not connect within the broker timeout: %v", err)
	}
	legit.Close()
	if elapsed := time.Since(started); elapsed >= 4*time.Second {
		t.Fatalf("legitimate login took %s during the flood", elapsed)
	}
}

func TestNATSGrantVersionTracksEffectivePermissions(t *testing.T) {
	cr := credentialServer("game", api.KindMinigame, api.PersistenceEphemeral)
	cr.Spec.Fleet = "games"
	s, _ := testService(t, cr)
	s.config.OfficialModeration = true
	secret := &core.Secret{}
	version := func() string { return natsGrantVersion(cr, secret, s.natsPermissions(cr)) }
	official := version()
	cr.Spec.Fleet = ""
	if official == version() {
		t.Fatal("removing moderation scope must invalidate the active broker grant")
	}
	current := version()
	cr.Spec.GameType = "other"
	if current != version() {
		t.Fatal("metadata independent of the granted subjects must preserve connections")
	}
}
