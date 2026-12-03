package main

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nkeys"
)

func TestStartupGateReportsUnreadyUntilTheAPIIsInstalled(t *testing.T) {
	gate := new(startupGate)
	probe := func(method, path string) (int, string) {
		recorder := httptest.NewRecorder()
		gate.ServeHTTP(recorder, httptest.NewRequest(method, path, nil))
		body, _ := io.ReadAll(recorder.Result().Body)
		return recorder.Code, strings.TrimSpace(string(body))
	}
	if code, _ := probe(http.MethodGet, "/healthz"); code != http.StatusOK {
		t.Fatalf("liveness while starting = %d", code)
	}
	gate.waitingFor("NATS JetStream")
	for _, path := range []string{"/readyz", "/nexus.v1.ServerService/ListServers"} {
		if code, body := probe(http.MethodGet, path); code != http.StatusServiceUnavailable || !strings.Contains(body, "waiting for NATS JetStream") {
			t.Fatalf("%s while starting = %d %q", path, code, body)
		}
	}
	if code, _ := probe(http.MethodPost, "/healthz"); code != http.StatusServiceUnavailable {
		t.Fatalf("only GET /healthz is answered while starting, got %d", code)
	}
	gate.ready(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "api:"+r.URL.Path) }))
	for _, path := range []string{"/healthz", "/readyz"} {
		if code, body := probe(http.MethodGet, path); code != http.StatusOK || body != "api:"+path {
			t.Fatalf("%s after startup = %d %q", path, code, body)
		}
	}
}

// lockedBuffer collects log output written from the retry loop's goroutine.
type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func TestConnectBusRetriesUntilTheBrokerStarts(t *testing.T) {
	// Reserve a port, then leave it closed: the broker has not started yet.
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	require(t, err)
	port := listener.Addr().(*net.TCPAddr).Port
	require(t, listener.Close())
	logs := new(lockedBuffer)
	log := slog.New(slog.NewTextHandler(logs, nil))
	retry := retryPolicy{initial: 20 * time.Millisecond, limit: 80 * time.Millisecond, attempt: 5 * time.Second}
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()

	type result struct {
		ready bool
		err   error
	}
	connected := make(chan result, 1)
	go func() {
		conn, bus, err := connectBus(ctx, fmt.Sprintf("nats://controlplane:broker-password@127.0.0.1:%d", port), retry, log)
		if err == nil {
			defer conn.Close()
			connected <- result{ready: bus != nil && conn.IsConnected()}
			return
		}
		connected <- result{err: err}
	}()
	// Several failed attempts must neither return nor exit.
	deadline := time.After(10 * time.Second)
	for strings.Count(logs.String(), "NATS JetStream is not ready") < 4 {
		select {
		case got := <-connected:
			t.Fatalf("returned before the broker existed: %+v", got)
		case <-deadline:
			t.Fatalf("no retries were attempted: %s", logs.String())
		case <-time.After(10 * time.Millisecond):
		}
	}
	if output := logs.String(); strings.Contains(output, "broker-password") || !strings.Contains(output, "retry_in=80ms") {
		t.Fatalf("retry log leaked the password or exceeded the backoff limit: %s", output)
	}

	broker, err := server.NewServer(&server.Options{
		Host: "127.0.0.1", Port: port, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true,
		Users: []*server.User{{Username: "controlplane", Password: "broker-password"}},
	})
	require(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	select {
	case got := <-connected:
		if got.err != nil || !got.ready {
			t.Fatalf("connection after the broker started: %+v", got)
		}
	case <-ctx.Done():
		t.Fatal("did not connect once the broker started")
	}
}

func TestConnectBusStopsOnShutdownAndRejectsMalformedURLs(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	retry := retryPolicy{initial: 10 * time.Millisecond, limit: 20 * time.Millisecond, attempt: time.Second}
	started := time.Now()
	if _, _, err := connectBus(t.Context(), "nats://user:pass word@", retry, log); err == nil ||
		strings.Contains(err.Error(), "pass") || time.Since(started) > time.Second {
		t.Fatalf("malformed URL must fail at once without echoing it: %v", err)
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	require(t, err)
	address := listener.Addr().String()
	require(t, listener.Close())
	ctx, cancel := context.WithTimeout(t.Context(), 200*time.Millisecond)
	defer cancel()
	if _, _, err := connectBus(ctx, "nats://"+address, retry, log); err == nil || ctx.Err() == nil {
		t.Fatalf("shutdown must end the retry loop: %v", err)
	}
}

func TestNATSKeysMatchTheCalloutConfiguration(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "nats-auth")
	var out bytes.Buffer
	require(t, generateNATSKeys([]string{dir}, &out))
	values := map[string]string{}
	for _, line := range strings.Split(strings.TrimSpace(out.String()), "\n") {
		name, value, _ := strings.Cut(line, "=")
		values[name] = value
	}
	if !nkeys.IsValidPublicAccountKey(values["nats.perServer.issuer"]) || !nkeys.IsValidPublicCurveKey(values["nats.perServer.xkey"]) {
		t.Fatalf("printed chart values %v", values)
	}
	if info, err := os.Stat(dir); err != nil || info.Mode().Perm() != 0700 {
		t.Fatalf("seed directory mode %v, %v", info, err)
	}
	for _, name := range []string{"account.seed", "curve.seed"} {
		if info, err := os.Stat(filepath.Join(dir, name)); err != nil || info.Mode().Perm() != 0600 {
			t.Fatalf("%s mode %v, %v", name, info, err)
		}
		seed, err := os.ReadFile(filepath.Join(dir, name))
		require(t, err)
		if len(seed) == 0 || strings.Contains(out.String(), string(seed)) {
			t.Fatalf("%s is empty or was printed", name)
		}
	}
	// The files are exactly what the control plane loads for the callout.
	cfg := config{natsWorkloadURL: "nats://nexus-nats:4222", natsAuthAccount: "$G",
		natsSigningSeed: filepath.Join(dir, "account.seed"), natsCurveSeed: filepath.Join(dir, "curve.seed")}
	auth, err := cfg.natsAuth()
	require(t, err)
	auth.Close()
	if err := generateNATSKeys([]string{dir}, io.Discard); err == nil {
		t.Fatal("replaced existing seeds")
	}
}

func TestPerServerNATSConfigurationIsAllOrNothing(t *testing.T) {
	t.Setenv("NEXUS_NATS_URL", "nats://localhost:4222")
	base := []string{"--store=memory"}
	if cfg, err := parseConfig(base); err != nil || cfg.workloadTokenTTL != 24*time.Hour {
		t.Fatalf("defaults = %v, %v", cfg.workloadTokenTTL, err)
	}
	if auth, err := (config{}).natsAuth(); auth != nil || err != nil {
		t.Fatalf("callout without configuration = %v, %v", auth, err)
	}
	for _, args := range [][]string{
		{"--nats-workload-url=nats://nexus-nats:4222"},
		{"--nats-signing-seed-file=/keys/account.seed", "--nats-curve-seed-file=/keys/curve.seed"},
		{"--nats-workload-url=nats://nexus-nats:4222", "--nats-signing-seed-file=/keys/account.seed", "--nats-curve-seed-file=/keys/curve.seed"},
		{"--workload-token-ttl=5m"},
	} {
		if _, err := parseConfig(append(base, args...)); err == nil {
			t.Fatalf("accepted %v", args)
		}
	}
	cfg, err := parseConfig(append(base, "--nats-workload-url=nats://nexus-nats:4222",
		"--nats-signing-seed-file=/keys/account.seed", "--nats-curve-seed-file=/keys/curve.seed",
		"--nats-system-url-file=/keys/system.url", "--workload-token-ttl=2h"))
	if err != nil || cfg.workloadTokenTTL != 2*time.Hour || cfg.natsAuthAccount != "$G" {
		t.Fatalf("complete configuration = %+v, %v", cfg, err)
	}
}

func TestFlagHelpOmitsEndpointCredentials(t *testing.T) {
	for _, name := range []string{"NEXUS_NATS_SYSTEM_URL", "NEXUS_NATS_WORKLOAD_URL", "NEXUS_S3_ENDPOINT", "NEXUS_NATS_URL", "NEXUS_DATABASE_URL"} {
		t.Setenv(name, "nats://user:fixture-secret@localhost")
	}
	for _, arg := range []string{"--help", "--unknown-option"} {
		var usage bytes.Buffer
		if _, err := parseConfigTo([]string{arg}, &usage); err == nil {
			t.Fatal("expected flag parser to stop")
		}
		if !strings.Contains(usage.String(), "-nats-system-url") || strings.Contains(usage.String(), "fixture-secret") {
			t.Fatal("usage should list the system URL option without its credentials")
		}
	}
}
