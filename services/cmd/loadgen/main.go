// Command loadgen exercises a disposable Nexus control plane over Connect and JetStream.
package main

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

type config struct {
	control, chart, database, report, workload        string
	servers, players, workers, operations, resultRate int
	timeout, assignmentTimeout                        time.Duration
}

type fixture struct {
	config
	key                  ed25519.PrivateKey
	databasePool         *pgxpool.Pool
	conn                 *nats.Conn
	js                   jetstream.JetStream
	heartbeats, presence jetstream.KeyValue
	http                 *http.Client
	base, admin, proxy   string
	serverAPI            nexusv1connect.ServerServiceClient
	playerAPI            nexusv1connect.PlayerServiceClient
	queueAPI             nexusv1connect.MatchmakingServiceClient
	economy              nexusv1connect.EconomyServiceClient
	progression          nexusv1connect.ProgressionServiceClient
}

func main() {
	var c config
	flag.StringVar(&c.control, "controlplane", "controlplane", "path to a prebuilt controlplane")
	flag.StringVar(&c.chart, "chart", "../deploy/helm/nexus/values.yaml", "chart values for the development catalog")
	flag.StringVar(&c.database, "database", os.Getenv("LOAD_DATABASE_URL"), "disposable PostgreSQL URL; creates a temporary schema")
	flag.StringVar(&c.report, "report", "", "directory for the control plane log and JSON-lines report")
	flag.StringVar(&c.workload, "workload", "all", "all, infrastructure, results, economy, or matchmaking")
	flag.IntVar(&c.servers, "servers", 32, "ready catalog servers, at least three")
	flag.IntVar(&c.players, "players", 64, "players across casual, ranked and four-player parties; multiple of 8")
	flag.IntVar(&c.workers, "workers", 16, "concurrent Connect and JetStream operations")
	flag.IntVar(&c.operations, "operations", 200, "operations per short workload")
	flag.IntVar(&c.resultRate, "result-rate", 50, "open-loop result admission target per second")
	flag.DurationVar(&c.assignmentTimeout, "assignment-timeout", 5*time.Minute, "time to drain matchmaking after opening seats")
	flag.DurationVar(&c.timeout, "timeout", 30*time.Minute, "whole invocation deadline")
	flag.Parse()
	if err := run(c); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run(c config) error {
	if c.database == "" || c.report == "" || c.servers < 3 || c.players < 16 || c.players%8 != 0 ||
		c.players > 20000 || c.workers < 1 || c.operations < 2 || c.resultRate < 1 {
		return errors.New("supply -database and -report, at least 3 servers, and 16–20000 players in multiples of 8")
	}
	if err := os.MkdirAll(c.report, 0o755); err != nil {
		return err
	}
	output, err := os.Create(filepath.Join(c.report, "metrics.jsonl"))
	if err != nil {
		return err
	}
	defer output.Close()
	ctx, cancel := platform.SignalContext()
	defer cancel()
	ctx, timeout := context.WithTimeout(ctx, c.timeout)
	defer timeout()
	f := fixture{config: c}
	cleanup, err := f.start(ctx)
	defer cleanup()
	if err != nil {
		return err
	}
	workloads := []struct {
		name string
		run  func(context.Context, *json.Encoder) error
	}{
		{"infrastructure", f.infrastructure},
		{"results", f.results},
		{"economy", f.purchaseAndGift},
		{"matchmaking", f.matchmaking},
	}
	found := false
	report := json.NewEncoder(output)
	for _, workload := range workloads {
		if c.workload == "all" || c.workload == workload.name {
			found = true
			if err := workload.run(ctx, report); err != nil {
				return fmt.Errorf("%s: %w", workload.name, err)
			}
		}
	}
	if !found {
		return fmt.Errorf("unknown workload %q", c.workload)
	}
	return nil
}

func (f *fixture) start(ctx context.Context) (func(), error) {
	var cleanups []func()
	cleanup := func() {
		for i := len(cleanups) - 1; i >= 0; i-- {
			cleanups[i]()
		}
	}
	root, err := pgxpool.New(ctx, f.database)
	if err != nil {
		return cleanup, err
	}
	cleanups = append(cleanups, root.Close)
	schema := "nexus_load_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	if _, err := root.Exec(ctx, "CREATE SCHEMA "+schema); err != nil {
		return cleanup, fmt.Errorf("create fixture schema: %w", err)
	}
	cleanups = append(cleanups, func() {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if _, err := root.Exec(ctx, "DROP SCHEMA "+schema+" CASCADE"); err != nil {
			fmt.Fprintln(os.Stderr, "drop load schema", schema, err)
		}
	})
	dsn, err := url.Parse(f.database)
	if err != nil || dsn.Scheme != "postgres" && dsn.Scheme != "postgresql" {
		return cleanup, errors.New("database must be a PostgreSQL URL")
	}
	params := dsn.Query()
	params.Set("search_path", schema)
	dsn.RawQuery = params.Encode()
	f.databasePool, err = pgxpool.New(ctx, dsn.String())
	if err != nil {
		return cleanup, err
	}
	cleanups = append(cleanups, f.databasePool.Close)
	work, err := os.MkdirTemp("", "nexus-load-")
	if err != nil {
		return cleanup, err
	}
	cleanups = append(cleanups, func() { _ = os.RemoveAll(work) })
	broker, err := server.NewServer(&server.Options{Host: "127.0.0.1", Port: -1, JetStream: true,
		StoreDir: filepath.Join(work, "jetstream"), NoSigs: true, NoLog: true})
	if err != nil {
		return cleanup, err
	}
	go broker.Start()
	cleanups = append(cleanups, func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(10 * time.Second) {
		return cleanup, errors.New("embedded JetStream failed to start")
	}
	f.conn, err = nats.Connect(broker.ClientURL())
	if err != nil {
		return cleanup, err
	}
	cleanups = append(cleanups, f.conn.Close)
	if f.js, err = jetstream.New(f.conn); err != nil {
		return cleanup, err
	}
	if _, f.key, err = ed25519.GenerateKey(nil); err != nil {
		return cleanup, err
	}
	keyfile := filepath.Join(work, "jwt")
	if err := os.WriteFile(keyfile, []byte(base64.StdEncoding.EncodeToString(f.key.Seed())), 0o600); err != nil {
		return cleanup, err
	}
	catalog, err := f.writeCatalog(work)
	if err != nil {
		return cleanup, err
	}
	addr, err := loopback()
	if err != nil {
		return cleanup, err
	}
	metrics, err := loopback()
	if err != nil {
		return cleanup, err
	}
	log, err := os.Create(filepath.Join(f.report, "controlplane.log"))
	if err != nil {
		return cleanup, err
	}
	cleanups = append(cleanups, func() { _ = log.Close() })
	cmd := exec.Command(f.control, "--kube=false", "--namespace=load", "--static-catalog="+catalog,
		"--store=postgres", "--database-url="+dsn.String(), "--nats-url="+broker.ClientURL(),
		"--jwt-private-key-file="+keyfile, "--addr="+addr, "--metrics-addr="+metrics, "--ticket-timeout=40m")
	for _, variable := range os.Environ() {
		if !strings.HasPrefix(variable, "NEXUS_") {
			cmd.Env = append(cmd.Env, variable)
		}
	}
	cmd.Stdout, cmd.Stderr = log, log
	if err := cmd.Start(); err != nil {
		return cleanup, err
	}
	done := make(chan struct{})
	go func() { _ = cmd.Wait(); close(done) }()
	cleanups = append(cleanups, func() {
		_ = cmd.Process.Signal(os.Interrupt)
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			_ = cmd.Process.Kill()
			<-done
		}
	})
	f.base = "http://" + addr
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.MaxIdleConnsPerHost = f.workers * 2
	f.http = &http.Client{Transport: transport, Timeout: 25 * time.Second}
	cleanups = append(cleanups, transport.CloseIdleConnections)
	ready, end := context.WithTimeout(ctx, 3*time.Minute)
	defer end()
	if err := poll(ready, 100*time.Millisecond, func() (bool, error) {
		select {
		case <-done:
			return false, errors.New("control plane exited; see controlplane.log")
		default:
		}
		req, _ := http.NewRequestWithContext(ready, http.MethodGet, f.base+"/readyz", nil)
		res, err := f.http.Do(req)
		if err != nil {
			return false, nil
		}
		res.Body.Close()
		return res.StatusCode == 200, nil
	}); err != nil {
		return cleanup, err
	}
	if f.heartbeats, err = f.js.KeyValue(ctx, "nexus_servers"); err != nil {
		return cleanup, err
	}
	if f.presence, err = f.js.KeyValue(ctx, "nexus_players"); err != nil {
		return cleanup, err
	}
	f.admin, err = f.token("admin", "admin:load", "", 0)
	if err != nil {
		return cleanup, err
	}
	f.proxy, err = f.token("proxy", "proxy:load", "", 0)
	if err != nil {
		return cleanup, err
	}
	f.serverAPI = nexusv1connect.NewServerServiceClient(f.http, f.base)
	f.playerAPI = nexusv1connect.NewPlayerServiceClient(f.http, f.base)
	f.queueAPI = nexusv1connect.NewMatchmakingServiceClient(f.http, f.base)
	f.economy = nexusv1connect.NewEconomyServiceClient(f.http, f.base)
	f.progression = nexusv1connect.NewProgressionServiceClient(f.http, f.base)
	if err := poll(ready, 100*time.Millisecond, func() (bool, error) {
		var rows int
		err := f.databasePool.QueryRow(ready, "SELECT count(*) FROM servers").Scan(&rows)
		return rows == f.servers, err
	}); err != nil {
		return cleanup, fmt.Errorf("wait for %d server projections: %w", f.servers, err)
	}
	fmt.Fprintf(os.Stderr, "load fixture ready: PID %d, %d servers, %d workers\n", cmd.Process.Pid, f.servers, f.workers)
	sample, stop := context.WithCancel(ctx)
	sampled := make(chan struct{})
	go func() {
		defer close(sampled)
		sampleProcess(sample, cmd.Process.Pid, filepath.Join(f.report, "controlplane-process.tsv"))
	}()
	cleanups = append(cleanups, func() { stop(); <-sampled })
	return cleanup, nil
}

func sampleProcess(ctx context.Context, pid int, path string) {
	file, err := os.Create(path)
	if err != nil {
		fmt.Fprintln(os.Stderr, "sample control-plane process:", err)
		return
	}
	defer file.Close()
	fmt.Fprintln(file, "epoch_ms\trss_kib\tcpu_pct")
	_ = poll(ctx, time.Second, func() (bool, error) {
		raw, err := exec.CommandContext(ctx, "ps", "-o", "rss=,pcpu=", "-p", fmt.Sprint(pid)).Output()
		if err != nil {
			return false, err
		}
		fields := strings.Fields(string(raw))
		if len(fields) == 2 {
			fmt.Fprintf(file, "%d\t%s\t%s\n", time.Now().UnixMilli(), fields[0], fields[1])
		}
		return false, nil
	})
}

func loopback() (string, error) {
	socket, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return "", err
	}
	defer socket.Close()
	return socket.Addr().String(), nil
}

func (f *fixture) token(role, subject, workload string, generation int64) (string, error) {
	return platform.SignToken(f.key, platform.Claims{Role: role, Subject: subject, ServerUID: workload,
		Generation: generation, ExpiresAt: time.Now().Add(f.timeout + time.Minute).Unix()})
}

func request[T any](msg *T, token string) *connect.Request[T] {
	req := connect.NewRequest(msg)
	req.Header().Set("Authorization", "Bearer "+token)
	return req
}

func put(ctx context.Context, kv jetstream.KeyValue, id string, msg proto.Message) error {
	raw, err := proto.Marshal(msg)
	if err != nil {
		return err
	}
	_, err = kv.Put(ctx, id, raw)
	return err
}

func poll(ctx context.Context, interval time.Duration, check func() (bool, error)) error {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		if ok, err := check(); ok || err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}

type metric struct {
	Workload       string  `json:"workload"`
	Attempted      int     `json:"attempted"`
	OK             int     `json:"ok"`
	Errors         int     `json:"errors"`
	FirstError     string  `json:"first_error,omitempty"`
	ElapsedSeconds float64 `json:"elapsed_s"`
	OKPerSecond    float64 `json:"ok_per_s"`
	P50            float64 `json:"p50_ms"`
	P95            float64 `json:"p95_ms"`
	P99            float64 `json:"p99_ms"`
	Max            float64 `json:"max_ms"`
}

func reportMetric(output *json.Encoder, name string, elapsed time.Duration, durations []time.Duration, failed int, firstError error) error {
	sort.Slice(durations, func(i, j int) bool { return durations[i] < durations[j] })
	percentile := func(p int) float64 {
		if len(durations) == 0 {
			return 0
		}
		return float64(durations[(len(durations)*p+99)/100-1]) / float64(time.Millisecond)
	}
	row := metric{Workload: name, Attempted: len(durations) + failed, OK: len(durations), Errors: failed,
		ElapsedSeconds: elapsed.Seconds(), OKPerSecond: float64(len(durations)) / elapsed.Seconds(),
		P50: percentile(50), P95: percentile(95), P99: percentile(99), Max: percentile(100)}
	if firstError != nil {
		row.FirstError = firstError.Error()
	}
	fmt.Fprintf(os.Stderr, "%s: %d ok, %d errors, %.1f/s, p50 %.2f ms, p95 %.2f ms, p99 %.2f ms\n",
		name, row.OK, row.Errors, row.OKPerSecond, row.P50, row.P95, row.P99)
	return errors.Join(output.Encode(row), firstError)
}

func (f *fixture) measure(ctx context.Context, output *json.Encoder, name string, count, rate int, run func(int) error) error {
	start := time.Now()
	durations := make([]time.Duration, 0, count)
	var firstError error
	failed := 0
	var mu sync.Mutex
	var group sync.WaitGroup
	for worker := range min(f.workers, count) {
		group.Go(func() {
			for i := worker; i < count; i += f.workers {
				begin := time.Now()
				if rate > 0 {
					begin = start.Add(time.Duration(i) * time.Second / time.Duration(rate))
					if wait := time.Until(begin); wait > 0 {
						select {
						case <-ctx.Done():
							return
						case <-time.After(wait):
						}
					}
				}
				if ctx.Err() != nil {
					return
				}
				err := run(i)
				elapsed := time.Since(begin)
				mu.Lock()
				if err != nil {
					failed++
					if firstError == nil {
						firstError = fmt.Errorf("operation %d: %w", i, err)
					}
				} else {
					durations = append(durations, elapsed)
				}
				mu.Unlock()
			}
		})
	}
	group.Wait()
	return errors.Join(reportMetric(output, name, time.Since(start), durations, failed, firstError), ctx.Err())
}

func ref(i int) *v1.PlayerRef {
	return &v1.PlayerRef{Uuid: uuid.NewSHA1(uuid.NameSpaceOID, fmt.Appendf(nil, "nexus-load-%d", i)).String(),
		Name: fmt.Sprintf("Load%08d", i)}
}
