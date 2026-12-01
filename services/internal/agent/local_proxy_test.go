package agent

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
)

func TestControlPlaneRelayUsesCurrentToken(t *testing.T) {
	var seen []string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen = append(seen, r.Method+" "+r.URL.Path+" "+r.Header.Get("Authorization"))
		if r.Header.Get("X-Forwarded-For") != "" {
			t.Error("relay disclosed the loopback client")
		}
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/proto")
		w.Write(append([]byte("echo:"), body...))
	}))
	defer upstream.Close()
	path := filepath.Join(t.TempDir(), "NEXUS_TOKEN")
	t.Setenv("NEXUS_TOKEN_FILE", path)
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", ControlplaneUrl: upstream.URL}, ControlToken: "boot-token"}
	relay, err := controlPlaneRelay(cfg, testLogger())
	if err != nil || relay == nil {
		t.Fatalf("relay = %v, %v", relay, err)
	}

	// Paper reaches the relay on the agent's local listener, next to AgentLocalService.
	service := newLocal(cfg, "10.0.0.15", nil)
	service.controlPlane = relay
	rpcPath, rpcHandler := nexusv1connect.NewAgentLocalServiceHandler(service)
	mux := http.NewServeMux()
	mux.Handle(rpcPath, rpcHandler)
	mux.Handle("/", service.controlPlane)
	local := httptest.NewServer(mux)
	defer local.Close()
	call := func(authorization string) string {
		t.Helper()
		request, err := http.NewRequest(http.MethodPost, local.URL+"/nexus.v1.ModerationService/GetActivePunishments", strings.NewReader("payload"))
		if err != nil {
			t.Fatal(err)
		}
		if authorization != "" {
			request.Header.Set("Authorization", authorization)
		}
		response, err := local.Client().Do(request)
		if err != nil {
			t.Fatal(err)
		}
		defer response.Body.Close()
		body, _ := io.ReadAll(response.Body)
		if response.StatusCode != http.StatusOK || string(body) != "echo:payload" {
			t.Fatalf("relayed response %d %q", response.StatusCode, body)
		}
		return seen[len(seen)-1]
	}
	const want = "POST /nexus.v1.ModerationService/GetActivePunishments Bearer "

	// Until the projected file exists, the token from the container environment is used.
	if got := call(""); got != want+"boot-token" {
		t.Fatalf("request before the file exists: %q", got)
	}
	reload := func(token string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(token+"\n"), 0600); err != nil {
			t.Fatal(err)
		}
		// The relay rereads the file at most once per refresh interval.
		relayTokens(t, relay).read = time.Time{}
	}
	reload("renewed-token")
	// Paper's own header is the token it started with: the relay replaces it.
	if got := call("Bearer boot-token"); got != want+"renewed-token" {
		t.Fatalf("request after renewal: %q", got)
	}
	reload("rotated-token")
	if got := call(""); got != want+"rotated-token" {
		t.Fatalf("request after rotation: %q", got)
	}
	// An unreadable file keeps the last token instead of sending none.
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	relayTokens(t, relay).read = time.Time{}
	if got := call(""); got != want+"rotated-token" {
		t.Fatalf("request with the file missing: %q", got)
	}

	// The agent's own RPCs are answered locally and never forwarded.
	before := len(seen)
	client := nexusv1connect.NewAgentLocalServiceClient(local.Client(), local.URL)
	identity, err := client.Identify(context.Background(), connect.NewRequest(&pb.IdentifyRequest{}))
	if err != nil || identity.Msg.GetIdentity().GetServerId() != "test" || len(seen) != before {
		t.Fatalf("local RPC = %v, %v, forwarded %d", identity, err, len(seen)-before)
	}

	upstream.Close()
	response, err := local.Client().Post(local.URL+"/nexus.v1.ServerService/GetServer", "application/proto", nil)
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if response.StatusCode != http.StatusBadGateway {
		t.Fatalf("unreachable control plane returned %d", response.StatusCode)
	}
}

func TestControlPlaneRelayNeedsTokenFileAndUpstream(t *testing.T) {
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", ControlplaneUrl: "http://controlplane:8080"}}
	t.Setenv("NEXUS_TOKEN_FILE", "")
	if relay, err := controlPlaneRelay(cfg, testLogger()); relay != nil || err != nil {
		t.Fatalf("relay without a token file = %v, %v", relay, err)
	}
	t.Setenv("NEXUS_TOKEN_FILE", "/var/run/nexus/token/NEXUS_TOKEN")
	for _, upstream := range []string{"", "controlplane:8080", localControlPlane} {
		cfg.Identity.ControlplaneUrl = upstream
		relay, err := controlPlaneRelay(cfg, testLogger())
		if relay != nil || (err == nil) != (upstream == "") {
			t.Fatalf("relay to %q = %v, %v", upstream, relay, err)
		}
	}
	cfg.Identity.ControlplaneUrl = "https://controlplane.example"
	if relay, err := controlPlaneRelay(cfg, testLogger()); relay == nil || err != nil {
		t.Fatalf("relay = %v, %v", relay, err)
	}
}

func TestRelayRedirectsPaperToTheAgent(t *testing.T) {
	const upstream = "http://controlplane:8080"
	for _, test := range []struct {
		kind         pb.ServerKind
		file         string
		wantRelay    bool
		wantIdentity string
	}{
		// A lobby learns the control-plane URL from its identity and from its environment.
		{pb.ServerKind_SERVER_KIND_LOBBY, "/var/run/nexus/token/NEXUS_TOKEN", true, localControlPlane},
		// A moderation-enabled game server only has the environment, and never holds the token.
		{pb.ServerKind_SERVER_KIND_MINIGAME, "/var/run/nexus/token/NEXUS_TOKEN", true, ""},
		{pb.ServerKind_SERVER_KIND_LOBBY, "", false, upstream},
	} {
		t.Setenv("NEXUS_TOKEN_FILE", test.file)
		t.Setenv("NEXUS_CONTROLPLANE_URL", upstream)
		cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", Kind: test.kind, ControlplaneUrl: upstream}, ControlToken: "boot-token"}
		service := newLocal(cfg, "10.0.0.15", nil)
		if err := service.relayControlPlane(cfg, testLogger()); err != nil {
			t.Fatal(err)
		}
		wantEnv := upstream
		if test.wantRelay {
			wantEnv = localControlPlane
		}
		wantToken := ""
		if !test.wantRelay && acceptsControlToken(test.kind) {
			wantToken = "boot-token"
		}
		if got := os.Getenv("NEXUS_CONTROLPLANE_URL"); (service.controlPlane != nil) != test.wantRelay || got != wantEnv ||
			service.identity.ControlplaneUrl != test.wantIdentity || service.identity.ControlplaneToken != wantToken {
			t.Fatalf("%s file=%q: relay=%v env=%q identity=%q", test.kind, test.file, service.controlPlane != nil, got, service.identity.ControlplaneUrl)
		}
		if cfg.Identity.ControlplaneUrl != upstream {
			t.Fatal("the agent lost the real control-plane URL")
		}
	}
}

func TestRelayCredentialsAreAbsentFromPaperProcess(t *testing.T) {
	t.Setenv("NEXUS_TOKEN", "agent-token")
	t.Setenv("NEXUS_TOKEN_FILE", "/agent/token")
	for _, kind := range []pb.ServerKind{
		pb.ServerKind_SERVER_KIND_LOBBY, pb.ServerKind_SERVER_KIND_PERSISTENT,
		pb.ServerKind_SERVER_KIND_MINIGAME, pb.ServerKind_SERVER_KIND_CUSTOM_GAME, pb.ServerKind_SERVER_KIND_LIMBO,
	} {
		t.Run(kind.String(), func(t *testing.T) {
			dir := t.TempDir()
			cfg := Config{DataDir: dir, Identity: &pb.ServerIdentity{Kind: kind}}
			paper, err := startPaper(cfg, []string{"/bin/sh", "-c",
				`printf '%s|%s' "${NEXUS_TOKEN-unset}" "${NEXUS_TOKEN_FILE-unset}" > credentials`}, true)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { killPaper(paper) })
			select {
			case <-paper.done():
			case <-t.Context().Done():
				t.Fatal(t.Context().Err())
			}
			got, err := os.ReadFile(filepath.Join(dir, "credentials"))
			if err != nil || string(got) != "unset|unset" {
				t.Fatalf("child credentials were present or could not be checked: %v", err)
			}
		})
	}
}

// relayTokens exposes the relay's token source so a test can force a reread.
func relayTokens(t *testing.T, handler http.Handler) *tokenFile {
	t.Helper()
	proxy, ok := handler.(*relay)
	if !ok {
		t.Fatalf("unexpected relay type %T", handler)
	}
	return proxy.tokens
}
