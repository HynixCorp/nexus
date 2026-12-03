package nexusctl

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

type testServers struct {
	nexusv1connect.UnimplementedServerServiceHandler
}

func (testServers) ListServers(_ context.Context, req *connect.Request[v1.ListServersRequest]) (*connect.Response[v1.ListServersResponse], error) {
	if req.Header().Get("Authorization") != "Bearer test-token" || req.Msg.GetPage().GetPageSize() != 5 ||
		req.Msg.GetPage().GetPageToken() != "cursor" || len(req.Msg.GameTypes) != 2 {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	return connect.NewResponse(&v1.ListServersResponse{
		Servers: []*v1.Server{{Id: "server-1", Phase: v1.ServerPhase_SERVER_PHASE_READY}}, NextPageToken: "next",
	}), nil
}

func TestListServers(t *testing.T) {
	mux := http.NewServeMux()
	path, handler := nexusv1connect.NewServerServiceHandler(testServers{})
	mux.Handle(path, handler)
	server := httptest.NewServer(mux)
	defer server.Close()
	t.Setenv("NEXUS_TOKEN", "test-token")
	t.Setenv("NEXUS_CONTROLPLANE_URL", server.URL)

	for _, test := range []struct {
		format string
		want   []string
	}{
		{"table", []string{"server-1", "READY", "Next page token: next"}},
		{"json", []string{`"id":"server-1"`, `"phase":"SERVER_PHASE_READY"`, `"nextPageToken":"next"`}},
	} {
		t.Run(test.format, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			err := Run(t.Context(), []string{"servers", "list", "-o", test.format, "-game", "uhc,skywars", "-page-size", "5", "-page-token", "cursor"}, &stdout, &stderr)
			if err != nil {
				t.Fatalf("Run: %v (%s)", err, stderr.String())
			}
			output := stdout.String()
			if test.format == "json" {
				var compact bytes.Buffer
				if err := json.Compact(&compact, stdout.Bytes()); err != nil {
					t.Fatal(err)
				}
				output = compact.String()
			}
			for _, want := range test.want {
				if !strings.Contains(output, want) {
					t.Errorf("output %q missing %q", stdout.String(), want)
				}
			}
		})
	}
}

func TestMint(t *testing.T) {
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	key, err := x509.MarshalPKCS8PrivateKey(private)
	if err != nil {
		t.Fatal(err)
	}
	encodedKey := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: key})
	now := time.Now().Truncate(time.Second)
	for _, role := range []string{"admin", "proxy", "server", "lobby"} {
		t.Run(role, func(t *testing.T) {
			token, err := mint(encodedKey, role, "example", 5*time.Minute, now)
			if err != nil {
				t.Fatal(err)
			}
			got, err := platform.VerifyToken(public, token, now)
			if err != nil {
				t.Fatal(err)
			}
			subjectRole := role
			if role == "lobby" {
				subjectRole = "server"
			}
			want := platform.Claims{
				Subject: subjectRole + ":example", Role: role, IssuedAt: now.Unix(), ExpiresAt: now.Add(5 * time.Minute).Unix(),
			}
			if got != want {
				t.Errorf("claims = %+v, want %+v", got, want)
			}
			if _, err := platform.VerifyToken(public, token, now.Add(5*time.Minute)); err == nil {
				t.Error("verifier accepted an expired token")
			}
		})
	}
	for _, test := range []struct {
		name string
		key  []byte
		role string
		id   string
		ttl  time.Duration
	}{
		{"unsupported role", encodedKey, "guest", "example", time.Minute},
		{"invalid ID", encodedKey, "admin", "example:extra", time.Minute},
		{"expired", encodedKey, "admin", "example", 0},
		{"malformed key", []byte("invalid PEM"), "admin", "example", time.Minute},
	} {
		t.Run(test.name, func(t *testing.T) {
			if _, err := mint(test.key, test.role, test.id, test.ttl, now); err == nil {
				t.Fatal("unexpectedly minted a token")
			}
		})
	}
}

func TestKeygen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "key.pem")
	args := []string{"tokens", "keygen", "-out", path}
	var stdout, stderr bytes.Buffer
	if err := Run(t.Context(), args, &stdout, &stderr); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm()&0o077 != 0 {
		t.Fatalf("private key permissions = %04o", info.Mode().Perm())
	}
	if stdout.Len() != 0 {
		t.Fatal("keygen wrote to stdout")
	}
	if err := Run(t.Context(), args, &stdout, &stderr); err == nil {
		t.Fatal("keygen overwrote existing key")
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := platform.ParseEd25519Private(data); err != nil {
		t.Fatal(err)
	}
}

func TestDestructiveCommandsRequireConfirmation(t *testing.T) {
	t.Setenv("NEXUS_TOKEN", "")
	for _, args := range [][]string{
		{"servers", "delete", "world"},
		{"growth", "delete-player-data", "player"},
		{"progression", "season", "end", "winter"},
		{"progression", "reset", "-key", "support", "-reason", "requested", "player"},
		{"progression", "remove-best-stat", "-key", "support", "-reason", "invalid", "player", "races", "time"},
	} {
		t.Run(strings.Join(args[:2], "_"), func(t *testing.T) {
			name, tail := commandName(args)
			for _, flag := range [][]string{nil, {"-confirm=false"}, {"-confirm"}} {
				command := append(append(strings.Fields(name), flag...), tail...)
				var out bytes.Buffer
				err := Run(t.Context(), command, &out, &out)
				want := "-confirm"
				if len(flag) > 0 && flag[0] == "-confirm" {
					want = "NEXUS_TOKEN is required"
				}
				if err == nil || !strings.Contains(err.Error(), want) {
					t.Fatalf("%s %v returned %v, want %s", name, flag, err, want)
				}
			}
		})
	}
}
