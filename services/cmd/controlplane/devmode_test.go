package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"google.golang.org/protobuf/proto"
)

func TestDevModeFlagValidation(t *testing.T) {
	t.Setenv("NEXUS_NATS_URL", "nats://localhost:4222")
	t.Setenv("NEXUS_KUBE", "")
	t.Setenv("NEXUS_STATIC_CATALOG", "")
	t.Setenv("NEXUS_STORE", "")
	t.Setenv("NEXUS_SNAPSHOT_ISSUER", "")
	t.Setenv("NEXUS_DATABASE_URL", "postgres://nexus@localhost/nexus")
	if cfg, err := parseConfig(nil); err != nil || !cfg.kube {
		t.Fatalf("Kubernetes must stay the default: kube=%v, %v", cfg.kube, err)
	}
	for _, test := range []struct {
		name string
		args []string
		env  string
		want string
	}{
		{name: "postgres store", args: []string{"--kube=false"}, want: "requires --store=memory"},
		{name: "explicit postgres", args: []string{"--kube=false", "--store=postgres"}, want: "requires --store=memory"},
		{name: "implicit store", args: []string{"--kube=false", "--database-url=postgres://load@localhost/load"}, want: "requires --store=memory"},
		{name: "env postgres", env: "false", want: "requires --store=memory"},
		{name: "catalog with kubernetes", args: []string{"--store=memory", "--static-catalog=/tmp/catalog"}, want: "only valid with --kube=false"},
		{name: "per-server NATS", args: []string{"--kube=false", "--store=memory", "--nats-workload-url=nats://nats:4222",
			"--nats-signing-seed-file=/keys/a", "--nats-curve-seed-file=/keys/c", "--nats-system-url=nats://sys:4222"}, want: "need Kubernetes"},
		{name: "snapshot issuer", args: []string{"--kube=false", "--store=memory", "--snapshot-issuer=shared"}, want: "--snapshot-issuer=disabled"},
		{name: "malformed env", env: "maybe", args: []string{"--store=memory"}, want: "NEXUS_KUBE must be a boolean"},
	} {
		t.Run(test.name, func(t *testing.T) {
			t.Setenv("NEXUS_KUBE", test.env)
			_, err := parseConfig(test.args)
			if err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("parseConfig(%v) with NEXUS_KUBE=%q = %v, want %q", test.args, test.env, err, test.want)
			}
		})
	}
	if cfg, err := parseConfig([]string{"--kube=false", "--store=postgres", "--database-url=postgres://load@localhost/load"}); err != nil || cfg.kube || cfg.store != "postgres" {
		t.Fatalf("explicit PostgreSQL development mode = kube %v store %q, %v", cfg.kube, cfg.store, err)
	}
	t.Setenv("NEXUS_KUBE", "false")
	t.Setenv("NEXUS_STATIC_CATALOG", "/srv/catalog")
	cfg, err := parseConfig([]string{"--store=memory"})
	if err != nil || cfg.kube || cfg.staticCatalog != "/srv/catalog" {
		t.Fatalf("environment dev mode = kube %v catalog %q, %v", cfg.kube, cfg.staticCatalog, err)
	}
	// The flag overrides the environment in both directions.
	if cfg, err := parseConfig([]string{"--store=memory", "--kube=true", "--static-catalog="}); err != nil || !cfg.kube {
		t.Fatalf("--kube=true over NEXUS_KUBE=false = %v, %v", cfg.kube, err)
	}
}

// TestDevModeServesTheCatalogWithoutKubernetes starts the control plane as
// `--kube=false --store=memory` against an embedded JetStream broker and checks
// that it becomes ready without a cluster, serves the static catalog, runs the
// leader-only moderation outbox at once, and accepts a server token that names
// no live MinecraftServer with its narrow workload permissions only.
func TestDevModeServesTheCatalogWithoutKubernetes(t *testing.T) {
	for _, name := range []string{"KUBECONFIG", "NEXUS_KUBE", "NEXUS_STATIC_CATALOG", "NEXUS_WEB_ORIGIN", "NEXUS_STRIPE_ENABLED",
		"NEXUS_REGION_PLANS", "NEXUS_S3_BUCKET", "NEXUS_SNAPSHOT_ISSUER", "NEXUS_NATS_WORKLOAD_URL", "NEXUS_STORE"} {
		t.Setenv(name, "")
	}
	broker, err := server.NewServer(&server.Options{Host: "127.0.0.1", Port: -1, JetStream: true,
		StoreDir: t.TempDir(), NoLog: true, NoSigs: true})
	require(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(10 * time.Second) {
		t.Fatal("embedded broker did not start")
	}

	catalog := t.TempDir()
	values, err := os.ReadFile(filepath.Join("..", "..", "..", "deploy", "helm", "nexus", "values.yaml"))
	require(t, err)
	require(t, os.WriteFile(filepath.Join(catalog, "10-chart-values.yaml"), values, 0o600))
	require(t, os.WriteFile(filepath.Join(catalog, "20-servers.yaml"), []byte(`apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata:
  name: dev-lobby
spec:
  kind: Lobby
  gameType: lobby
  templateRef: lobby
  image: nexus/paper:dev
  maxPlayers: 20
status:
  phase: Ready
  podIP: 127.0.0.1
  port: 25565
`), 0o600))

	_, signing, err := ed25519.GenerateKey(rand.Reader)
	require(t, err)
	cfg, err := parseConfig([]string{"--kube=false", "--store=memory", "--static-catalog=" + catalog,
		"--nats-url=" + broker.ClientURL(), "--addr=127.0.0.1:0", "--metrics-addr=127.0.0.1:0", "--paper-moderation"})
	require(t, err)
	logs := new(lockedBuffer)
	log := slog.New(slog.NewJSONHandler(logs, nil))
	gate := new(startupGate)
	api := httptest.NewServer(gate)
	defer api.Close()
	ctx, cancel := context.WithCancel(t.Context())
	stopped := make(chan error, 1)
	go func() { stopped <- start(ctx, cfg, signing, signing.Public().(ed25519.PublicKey), gate, log) }()
	defer func() {
		cancel()
		select {
		case err := <-stopped:
			if err != nil && ctx.Err() == nil {
				t.Errorf("control plane stopped: %v", err)
			}
		case <-time.After(15 * time.Second):
			t.Error("control plane did not stop")
		}
	}()

	waitReady(t, api.URL, stopped)
	// Games keep adding chart templates, so require a populated catalog rather than an exact count.
	output := logs.String()
	count := regexp.MustCompile(`"templates":(\d+)`).FindStringSubmatch(output)
	if !strings.Contains(output, "DEVELOPMENT MODE") || count == nil || count[1] == "0" {
		t.Fatalf("startup must warn about development mode and report the catalog: %s", output)
	}

	token := func(claims platform.Claims) string {
		now := time.Now()
		claims.IssuedAt, claims.ExpiresAt = now.Unix(), now.Add(time.Hour).Unix()
		signed, err := platform.SignToken(signing, claims)
		require(t, err)
		return signed
	}
	lobbyToken := token(platform.Claims{Role: "lobby", Subject: "server:lobby"})

	templates := nexusv1connect.NewTemplateServiceClient(http.DefaultClient, api.URL)
	listed, err := templates.ListTemplates(t.Context(), authorized(&v1.ListTemplatesRequest{}, lobbyToken))
	require(t, err)
	var ids []string
	for _, template := range listed.Msg.Templates {
		ids = append(ids, template.Id)
	}
	for _, want := range []string{"lobby", "uhc", "survival-vanilla"} {
		if !slices.Contains(ids, want) {
			t.Fatalf("ListTemplates = %v, missing chart template %q", ids, want)
		}
	}

	servers := nexusv1connect.NewServerServiceClient(http.DefaultClient, api.URL)
	var found *v1.Server
	deadline := time.Now().Add(10 * time.Second)
	for found == nil && time.Now().Before(deadline) {
		reply, err := servers.ListServers(t.Context(), authorized(&v1.ListServersRequest{}, lobbyToken))
		require(t, err)
		for _, server := range reply.Msg.Servers {
			if server.Id == "dev-lobby" {
				found = server
			}
		}
		time.Sleep(50 * time.Millisecond)
	}
	if found == nil || found.Phase != v1.ServerPhase_SERVER_PHASE_READY || found.GetAddress().GetPort() != 25565 {
		t.Fatalf("ListServers did not project the static MinecraftServer: %v", found)
	}

	broker2, err := nats.Connect(broker.ClientURL())
	require(t, err)
	defer broker2.Close()
	events, err := broker2.SubscribeSync("nexus.moderation.punishment")
	require(t, err)
	require(t, broker2.Flush())

	moderation := nexusv1connect.NewModerationServiceClient(http.DefaultClient, api.URL)
	player := "6f1c6a4e-1b7a-4b55-9f39-0d1f7f6c2a11"
	issued, err := moderation.IssuePunishment(t.Context(), authorized(&v1.IssuePunishmentRequest{
		PlayerUuid: player, Kind: v1.PunishmentKind_PUNISHMENT_KIND_MUTE, Reason: "dev-mode",
	}, token(platform.Claims{Role: "admin", Subject: "admin:test"})))
	require(t, err)
	// The outbox worker is leader-only. Without a Lease it must already run.
	message, err := events.NextMsg(10 * time.Second)
	if err != nil {
		t.Fatalf("the moderation outbox did not publish without leader election: %v", err)
	}
	var event v1.PunishmentEvent
	require(t, proto.Unmarshal(message.Data, &event))
	if event.GetPunishment().GetId() != issued.Msg.GetPunishment().GetId() {
		t.Fatalf("published %v, issued %v", event.GetPunishment().GetId(), issued.Msg.GetPunishment().GetId())
	}

	// A server-scoped workload token for a server the catalog does not contain.
	workload := token(platform.Claims{Role: "server", Subject: "server:paper-1", ServerUID: "dev-paper-1"})
	active, err := moderation.GetActivePunishments(t.Context(), authorized(&v1.GetActivePunishmentsRequest{
		PlayerUuid: player, ServerId: "paper-1"}, workload))
	require(t, err)
	if len(active.Msg.Punishments) != 1 {
		t.Fatalf("active punishments through an unbound workload token = %v", active.Msg.Punishments)
	}
	_, err = moderation.IssuePunishment(t.Context(), authorized(&v1.IssuePunishmentRequest{
		PlayerUuid: player, Kind: v1.PunishmentKind_PUNISHMENT_KIND_KICK, Reason: "escalation"}, workload))
	if connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("an unbound workload token must keep its narrow permissions, got %v", err)
	}
	_, err = servers.ListServers(t.Context(), authorized(&v1.ListServersRequest{}, workload))
	if connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("ListServers with a workload token = %v", err)
	}
}

func authorized[T any](message *T, token string) *connect.Request[T] {
	request := connect.NewRequest(message)
	request.Header().Set("Authorization", "Bearer "+token)
	return request
}

func waitReady(t *testing.T, base string, stopped <-chan error) {
	t.Helper()
	deadline := time.Now().Add(20 * time.Second)
	for {
		select {
		case err := <-stopped:
			t.Fatalf("control plane exited before it was ready: %v", err)
		default:
		}
		response, err := http.Get(base + "/readyz")
		if err == nil {
			body, _ := io.ReadAll(response.Body)
			response.Body.Close()
			if response.StatusCode == http.StatusOK {
				return
			}
			if time.Now().After(deadline) {
				t.Fatalf("readyz = %d %s", response.StatusCode, strings.TrimSpace(string(body)))
			}
		} else if time.Now().After(deadline) {
			t.Fatal(fmt.Errorf("readyz: %w", err))
		}
		time.Sleep(50 * time.Millisecond)
	}
}
