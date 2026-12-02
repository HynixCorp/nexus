package controlplane

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"k8s.io/apimachinery/pkg/util/yaml"
	sigsyaml "sigs.k8s.io/yaml"
)

func TestChartNATSRoles(t *testing.T) {
	rendered := os.Getenv("NEXUS_TEST_RENDERED_CHART")
	if rendered == "" {
		t.Skip("set NEXUS_TEST_RENDERED_CHART to a Helm manifest with bundled NATS")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	config := renderedNATSConfig(t, rendered)
	for _, role := range []string{"controlplane", "proxy", "agent", "lobby", "official"} {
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
		{agent, agentErrors, sessionresult.Prefix + "game"},
		{agent, agentErrors, "$KV.nexus_players." + ownerID},
		{lobby, lobbyErrors, assignmentSubject},
		{lobby, lobbyErrors, sessionresult.Prefix + "game"},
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

// renderChart renders the chart with the development values, or skips without Helm.
func renderChart(t *testing.T, arguments ...string) string {
	t.Helper()
	helm, err := exec.LookPath("helm")
	if err != nil {
		t.Skip("helm is not installed")
	}
	chart := filepath.Join("..", "..", "..", "deploy", "helm", "nexus")
	command := exec.CommandContext(t.Context(), helm, append([]string{"template", "nexus", chart}, arguments...)...)
	var stderr bytes.Buffer
	command.Stderr = &stderr
	rendered, err := command.Output()
	if err != nil {
		t.Fatalf("render chart: %v: %s", err, stderr.String())
	}
	manifest := filepath.Join(t.TempDir(), "nexus.yaml")
	must(t, os.WriteFile(manifest, rendered, 0600))
	return manifest
}

// TestChartModerationSubjects checks that only official Paper roles get
// moderation subjects, and only when Paper moderation is enabled.
func TestChartModerationSubjects(t *testing.T) {
	chart := filepath.Join("..", "..", "..", "deploy", "helm", "nexus")
	for _, tc := range []struct {
		enabled bool
		values  []string
	}{
		{true, nil},
		{false, []string{"--set", "auth.moderation.officialServers=false"}},
		{false, []string{"--set", "auth.paperModeration=false"}},
		{true, []string{"--set", "auth.moderation.officialServers=false", "--set", "auth.paperModeration=true"}},
	} {
		enabled := tc.enabled
		manifest := renderChart(t, append([]string{"-f", filepath.Join(chart, "values-dev.yaml")}, tc.values...)...)
		raw, err := os.ReadFile(manifest)
		must(t, err)
		configured := fmt.Sprintf("name: NEXUS_MODERATION_OFFICIAL_SERVERS, value: %q", fmt.Sprint(enabled))
		if count := bytes.Count(raw, []byte(configured)); count != 2 {
			t.Fatalf("operator and control plane must agree on moderation (%v), matched %d deployments for %v", enabled, count, tc.values)
		}
		for _, name := range []string{"NEXUS_OFFICIAL_NATS_SECRET", "NATS_OFFICIAL_PASSWORD"} {
			if present := bytes.Contains(raw, []byte("name: "+name)); present != enabled {
				t.Fatalf("render with moderation=%v has %s: %v", enabled, name, present)
			}
		}
		for _, role := range []string{"controlplane", "proxy", "agent", "lobby", "official"} {
			t.Setenv("NATS_"+strings.ToUpper(role)+"_PASSWORD", "test-"+role)
		}
		dir := t.TempDir()
		path := filepath.Join(dir, "nats.conf")
		must(t, os.WriteFile(path, []byte(renderedNATSConfig(t, manifest)), 0600))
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
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		control, err := nats.Connect(broker.ClientURL(), nats.UserInfo("controlplane", "test-controlplane"))
		must(t, err)
		for _, role := range []string{"agent", "lobby", "official"} {
			// Denied subscriptions are reported asynchronously; delivery is what matters here.
			conn, err := nats.Connect(broker.ClientURL(), nats.UserInfo(role, "test-"+role),
				nats.ErrorHandler(func(*nats.Conn, *nats.Subscription, error) {}))
			if role == "official" && !enabled {
				if err == nil {
					conn.Close()
					t.Fatal("broker accepted an official login with moderation disabled")
				}
				continue
			}
			must(t, err)
			for _, subject := range []string{punishmentSubject, reportSubject} {
				subscription, err := conn.SubscribeSync(subject)
				must(t, err)
				must(t, conn.FlushWithContext(ctx))
				must(t, control.Publish(subject, []byte("event")))
				must(t, control.FlushWithContext(ctx))
				_, err = subscription.NextMsg(300 * time.Millisecond)
				if received := err == nil; received != (enabled && role != "agent") {
					t.Fatalf("%s with paperModeration=%v received %s: %v", role, enabled, subject, received)
				}
			}
			// Role changes reach Paper either way, so permission bundles refresh.
			roleChanges, err := conn.SubscribeSync(playerRolesSubject)
			must(t, err)
			must(t, conn.FlushWithContext(ctx))
			must(t, control.Publish(playerRolesSubject, []byte("event")))
			must(t, control.FlushWithContext(ctx))
			if _, err := roleChanges.NextMsg(time.Second); err != nil {
				t.Fatalf("%s with paperModeration=%v did not receive role changes: %v", role, enabled, err)
			}
			// Staff chat stays with the proxy either way.
			staff, err := conn.SubscribeSync("nexus.moderation.staff-chat")
			must(t, err)
			must(t, conn.FlushWithContext(ctx))
			must(t, control.Publish("nexus.moderation.staff-chat", []byte("event")))
			must(t, control.FlushWithContext(ctx))
			if _, err := staff.NextMsg(300 * time.Millisecond); err == nil {
				t.Fatalf("%s received staff chat", role)
			}
			conn.Close()
		}
		proxy, err := nats.Connect(broker.ClientURL(), nats.UserInfo("proxy", "test-proxy"))
		must(t, err)
		proxyRoles, err := proxy.SubscribeSync(playerRolesSubject)
		must(t, err)
		must(t, proxy.FlushWithContext(ctx))
		must(t, control.Publish(playerRolesSubject, []byte("event")))
		must(t, control.FlushWithContext(ctx))
		if _, err := proxyRoles.NextMsg(time.Second); err != nil {
			t.Fatalf("proxy did not receive role changes: %v", err)
		}
		proxy.Close()
		control.Close()
		cancel()
	}
}

// TestChartCustomResourcesMatchTypes rejects chart values that name fields the
// CRDs do not declare, which a server-side apply would refuse at install time.
func TestChartCustomResourcesMatchTypes(t *testing.T) {
	chart := filepath.Join("..", "..", "..", "deploy", "helm", "nexus")
	for _, values := range []string{"values-dev.yaml", "values-prod.yaml"} {
		file, err := os.Open(renderChart(t, "-f", filepath.Join(chart, values)))
		must(t, err)
		defer file.Close()
		documents := yaml.NewYAMLReader(bufio.NewReader(file))
		checked := 0
		for {
			document, err := documents.Read()
			if errors.Is(err, io.EOF) {
				break
			}
			must(t, err)
			var header struct {
				APIVersion string `json:"apiVersion"`
				Kind       string `json:"kind"`
				Metadata   struct {
					Name string `json:"name"`
				} `json:"metadata"`
			}
			must(t, sigsyaml.Unmarshal(document, &header))
			var typed any
			switch header.Kind {
			case "ServerTemplate":
				typed = new(api.ServerTemplate)
			case "ServerFleet":
				typed = new(api.ServerFleet)
			case "NodePool":
				typed = new(api.NodePool)
			case "MinecraftServer":
				typed = new(api.MinecraftServer)
			default:
				continue
			}
			if header.APIVersion != api.GroupVersion.String() {
				t.Fatalf("%s %s uses API version %q", header.Kind, header.Metadata.Name, header.APIVersion)
			}
			if err := sigsyaml.UnmarshalStrict(document, typed); err != nil {
				t.Errorf("%s: %s %s does not match its CRD type: %v", values, header.Kind, header.Metadata.Name, err)
			}
			checked++
		}
		if checked == 0 {
			t.Fatalf("%s rendered no Nexus custom resources", values)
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
