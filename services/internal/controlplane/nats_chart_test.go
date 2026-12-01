package controlplane

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"k8s.io/apimachinery/pkg/util/yaml"
)

func TestChartNATSRoles(t *testing.T) {
	rendered := os.Getenv("NEXUS_TEST_RENDERED_CHART")
	if rendered == "" {
		t.Skip("set NEXUS_TEST_RENDERED_CHART to a Helm manifest with bundled NATS")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	config := renderedNATSConfig(t, rendered)
	for _, role := range []string{"controlplane", "proxy", "agent", "lobby"} {
		t.Setenv("NATS_"+strings.ToUpper(role)+"_PASSWORD", "test-"+role)
	}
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
	if !broker.ReadyForConnections(time.Second * 3) {
		t.Fatal("embedded broker did not start")
	}
	unauth, err := nats.Connect(broker.ClientURL(), nats.Timeout(time.Second))
	if err == nil {
		unauth.Close()
		t.Fatal("bundled broker accepted an unauthenticated connection")
	}
	connectRole := func(role string) (*nats.Conn, <-chan error) {
		t.Helper()
		violations := make(chan error, 20)
		conn, err := nats.Connect(broker.ClientURL(), nats.UserInfo(role, "test-"+role),
			nats.ErrorHandler(func(_ *nats.Conn, _ *nats.Subscription, err error) { violations <- err }))
		must(t, err)
		t.Cleanup(conn.Close)
		return conn, violations
	}

	ctrl, _ := connectRole("controlplane")
	bus, err := NewNATSBus(ctx, ctrl, quietLogger())
	must(t, err)
	agent, agentErrors := connectRole("agent")
	agentJS, err := jetstream.New(agent)
	must(t, err)
	servers, err := agentJS.KeyValue(ctx, serverBucket)
	must(t, err)
	_, err = servers.Put(ctx, "game", []byte("heartbeat"))
	must(t, err)
	must(t, agent.Publish("nexus.server.heartbeat.game", nil))
	_, err = agentJS.Publish(ctx, matchSubject, []byte("result"))
	must(t, err)

	proxy, proxyErrors := connectRole("proxy")
	proxyJS, err := jetstream.New(proxy)
	must(t, err)
	proxyKV, err := proxyJS.KeyValue(ctx, playerBucket)
	must(t, err)
	revision, err := proxyKV.Create(ctx, ownerID, []byte("lobby"))
	must(t, err)
	_, err = proxyKV.Update(ctx, ownerID, []byte("game"), revision)
	must(t, err)
	location, err := proxyKV.Get(ctx, ownerID)
	must(t, err)
	if string(location.Value()) != "game" {
		t.Fatal("proxy could not write and read player KV")
	}

	lobby, lobbyErrors := connectRole("lobby")
	for _, conn := range []*nats.Conn{proxy, lobby} {
		js, err := jetstream.New(conn)
		must(t, err)
		bucket, err := js.KeyValue(ctx, serverBucket)
		must(t, err)
		watch, err := bucket.WatchAll(ctx)
		must(t, err)
		select {
		case item := <-watch.Updates():
			if item == nil || item.Key() != "game" {
				t.Fatalf("KV watcher did not receive heartbeat: %v", item)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		must(t, watch.Stop())
		subscription, err := conn.SubscribeSync(assignmentSubject)
		must(t, err)
		must(t, conn.FlushWithContext(ctx))
		must(t, bus.Publish(ctx, assignmentSubject, []byte("assignment")))
		_, err = subscription.NextMsgWithContext(ctx)
		must(t, err)
		must(t, subscription.Unsubscribe())
	}
	must(t, lobby.Publish("nexus.server.heartbeat.lobby", nil))
	for _, test := range []struct {
		conn    *nats.Conn
		errors  <-chan error
		subject string
	}{
		{agent, agentErrors, assignmentSubject},
		{agent, agentErrors, "$KV.nexus_players." + ownerID},
		{lobby, lobbyErrors, assignmentSubject},
		{lobby, lobbyErrors, "$KV.nexus_players." + ownerID},
		{proxy, proxyErrors, "$KV.nexus_servers.game"},
	} {
		must(t, test.conn.Publish(test.subject, nil))
		must(t, test.conn.FlushWithContext(ctx))
		select {
		case err := <-test.errors:
			if !strings.Contains(err.Error(), "Permissions Violation") ||
				!strings.Contains(strings.ToLower(err.Error()), strings.ToLower(test.subject)) {
				t.Fatalf("unexpected NATS error for %s: %v", test.subject, err)
			}
		case <-ctx.Done():
			t.Fatalf("broker did not deny published subject %s", test.subject)
		}
	}
}

func renderedNATSConfig(t *testing.T, path string) string {
	t.Helper()
	file, err := os.Open(path)
	must(t, err)
	defer file.Close()
	decoder := yaml.NewYAMLOrJSONDecoder(file, 4096)
	for {
		var manifest struct {
			Kind string
			Data map[string]string
		}
		err := decoder.Decode(&manifest)
		if errors.Is(err, io.EOF) {
			t.Fatal("rendered chart has no bundled nats.conf")
		}
		must(t, err)
		if config := manifest.Data["nats.conf"]; manifest.Kind == "ConfigMap" && config != "" {
			return config
		}
	}
}
