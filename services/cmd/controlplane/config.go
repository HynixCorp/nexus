package main

import (
	"bytes"
	"crypto/ed25519"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/nats-io/nats.go"
)

type config struct {
	cp.Config
	apiAddr, metricsAddr                                             string
	store, database, nats                                            string
	kubeconfig, leaseName                                            string
	privateKeyFile                                                   string
	publicKeyFile                                                    string
	snapshotMode                                                     string
	natsWorkloadURL, natsAuthAccount, natsSigningSeed, natsCurveSeed string
	natsSystemURL, natsSystemURLFile                                 string
	workloadTokenTTL                                                 time.Duration
	s3Endpoint, s3Bucket                                             string
	// kube is false in the Kubernetes-free development mode.
	kube          bool
	staticCatalog string
}

func parseConfig(args []string) (config, error) {
	return parseConfigTo(args, os.Stderr)
}

func parseConfigTo(args []string, output io.Writer) (config, error) {
	cfg := config{Config: cp.DefaultConfig(), workloadTokenTTL: cp.DefaultWorkloadTokenTTL}
	cfg.SourceURL = os.Getenv("NEXUS_SOURCE_URL")
	kube := true
	if value := os.Getenv("NEXUS_KUBE"); value != "" {
		enabled, err := strconv.ParseBool(value)
		if err != nil {
			return cfg, errors.New("NEXUS_KUBE must be a boolean")
		}
		kube = enabled
	}
	for _, name := range []string{"NEXUS_PAPER_MODERATION", "NEXUS_MODERATION_OFFICIAL_SERVERS"} {
		if value, set := os.LookupEnv(name); set {
			enabled, err := strconv.ParseBool(value)
			if err != nil {
				return cfg, fmt.Errorf("%s must be a boolean", name)
			}
			cfg.OfficialModeration = enabled
		}
	}
	if value := os.Getenv("NEXUS_GAME_SERVER_READS"); value != "" {
		enabled, err := strconv.ParseBool(value)
		if err != nil {
			return cfg, errors.New("NEXUS_GAME_SERVER_READS must be a boolean")
		}
		cfg.GameServerReads = enabled
	}
	fs := flag.NewFlagSet("controlplane", flag.ContinueOnError)
	fs.SetOutput(output)
	fs.StringVar(&cfg.apiAddr, "addr", platform.Env("NEXUS_CONTROLPLANE_ADDR", ":8080"), "Connect and probe listen address")
	fs.StringVar(&cfg.metricsAddr, "metrics-addr", platform.Env("NEXUS_METRICS_ADDR", ":9090"), "Prometheus listen address")
	fs.StringVar(&cfg.store, "store", platform.Env("NEXUS_STORE", "postgres"), "metadata store (postgres or memory)")
	fs.StringVar(&cfg.database, "database-url", "", "PostgreSQL DSN (default from NEXUS_DATABASE_URL)")
	fs.StringVar(&cfg.nats, "nats-url", "", "JetStream-enabled NATS URL (default from NEXUS_NATS_URL)")
	fs.StringVar(&cfg.Namespace, "namespace", platform.Env("NEXUS_NAMESPACE", platform.Env("POD_NAMESPACE", cfg.Namespace)), "Kubernetes resource namespace")
	fs.StringVar(&cfg.PlayDomain, "play-domain", platform.Env("NEXUS_PLAY_DOMAIN", cfg.PlayDomain), "wildcard routing base domain")
	fs.StringVar(&cfg.kubeconfig, "kubeconfig", platform.Env("KUBECONFIG", ""), "optional kubeconfig path")
	fs.StringVar(&cfg.leaseName, "lease-name", platform.Env("NEXUS_LEASE_NAME", "nexus-controlplane"), "namespace-local Lease for control-plane workers")
	fs.StringVar(&cfg.privateKeyFile, "jwt-private-key-file", platform.Env("NEXUS_JWT_PRIVATE_KEY_FILE", ""), "Ed25519 signing key file")
	fs.StringVar(&cfg.publicKeyFile, "jwt-public-key-file", platform.Env("NEXUS_JWT_PUBLIC_KEY_FILE", ""), "Ed25519 verification key file")
	fs.StringVar(&cfg.snapshotMode, "snapshot-issuer", platform.Env("NEXUS_SNAPSHOT_ISSUER", "disabled"), "snapshot credential issuer (disabled, shared, minio, or b2)")
	fs.StringVar(&cfg.natsWorkloadURL, "nats-workload-url", "", "broker URL written into per-server workload Secrets; enables the NATS auth callout")
	fs.StringVar(&cfg.natsAuthAccount, "nats-auth-account", platform.Env("NEXUS_NATS_AUTH_ACCOUNT", "$G"), "NATS account that per-server workload logins join")
	fs.StringVar(&cfg.natsSigningSeed, "nats-signing-seed-file", os.Getenv("NEXUS_NATS_AUTH_SIGNING_SEED_FILE"), "NATS account seed file for the auth callout")
	fs.StringVar(&cfg.natsCurveSeed, "nats-curve-seed-file", os.Getenv("NEXUS_NATS_AUTH_CURVE_SEED_FILE"), "NATS curve seed file for the auth callout")
	fs.StringVar(&cfg.natsSystemURL, "nats-system-url", "", "system-account broker URL for active grant revocation")
	fs.StringVar(&cfg.natsSystemURLFile, "nats-system-url-file", os.Getenv("NEXUS_NATS_SYSTEM_URL_FILE"), "file containing the authenticated system-account broker URL")
	fs.BoolVar(&cfg.OfficialModeration, "paper-moderation", cfg.OfficialModeration, "legacy alias for --official-moderation")
	fs.BoolVar(&cfg.OfficialModeration, "official-moderation", cfg.OfficialModeration, "enable Paper moderation for network-operated servers")
	fs.StringVar(&cfg.s3Endpoint, "s3-endpoint", "", "MinIO endpoint for snapshot credential issuance")
	fs.StringVar(&cfg.s3Bucket, "s3-bucket", os.Getenv("NEXUS_S3_BUCKET"), "bucket for the MinIO snapshot policy")
	fs.BoolVar(&cfg.kube, "kube", kube, "use the Kubernetes API; false starts the single-process development mode")
	fs.StringVar(&cfg.staticCatalog, "static-catalog", os.Getenv("NEXUS_STATIC_CATALOG"), "development mode only: ServerTemplate, MinecraftServer and ServerFleet YAML file or directory")

	durations := []struct {
		env, name, description string
		target                 *time.Duration
		input                  *string
	}{
		{env: "NEXUS_PING_COOLDOWN", name: "ping-cooldown", description: "minimum delay between ping wakes", target: &cfg.PingCooldown},
		{env: "NEXUS_DEFAULT_BOOT_TIME", name: "default-boot-time", description: "initial boot ETA", target: &cfg.DefaultBootTime},
		{env: "NEXUS_TICKET_TIMEOUT", name: "ticket-timeout", description: "matchmaking ticket lifetime", target: &cfg.TicketTimeout},
		{env: "NEXUS_QUEUE_PRIORITY_MAX_WAIT", name: "queue-priority-max-wait", description: "maximum head start for priority tickets", target: &cfg.PriorityMaxWait},
		{env: "NEXUS_RESERVATION_TTL", name: "reservation-ttl", description: "reserved slot lifetime", target: &cfg.ReservationTTL},
		{env: "NEXUS_WORKLOAD_TOKEN_TTL", name: "workload-token-ttl", description: "lifetime of issued workload tokens, renewed at half-life", target: &cfg.workloadTokenTTL},
	}
	for i := range durations {
		d := &durations[i]
		d.input = fs.String(d.name, platform.Env(d.env, d.target.String()), d.description)
	}
	batches := []struct {
		env, name, description string
		target                 *int
	}{
		{"NEXUS_MATCHMAKING_BATCH_SIZE", "matchmaking-batch-size", "base dispatch batch size", &cfg.DispatchBatchSize},
		{"NEXUS_MATCHMAKING_MAX_BATCH_SIZE", "matchmaking-max-batch-size", "adaptive dispatch batch limit", &cfg.DispatchMaxBatchSize},
	}
	for _, batch := range batches {
		if value, set := os.LookupEnv(batch.env); set {
			size, err := strconv.Atoi(value)
			if err != nil {
				return cfg, fmt.Errorf("%s must be an integer", batch.env)
			}
			*batch.target = size
		}
		fs.IntVar(batch.target, batch.name, *batch.target, batch.description)
	}
	if err := fs.Parse(args); err != nil {
		return cfg, err
	}
	if fs.NArg() != 0 {
		return cfg, errors.New("unexpected positional arguments")
	}
	configured := make(map[string]bool)
	fs.Visit(func(f *flag.Flag) { configured[f.Name] = true })
	// FlagSet includes registered defaults in help and parse-error output.
	// Read potentially credential-bearing endpoints only after parsing.
	if !configured["nats-system-url"] {
		cfg.natsSystemURL = os.Getenv("NEXUS_NATS_SYSTEM_URL")
	}
	if !configured["nats-workload-url"] {
		cfg.natsWorkloadURL = os.Getenv("NEXUS_NATS_WORKLOAD_URL")
	}
	if !configured["s3-endpoint"] {
		cfg.s3Endpoint = os.Getenv("NEXUS_S3_ENDPOINT")
	}
	if !configured["database-url"] {
		cfg.database = platform.Env("NEXUS_DATABASE_URL", "")
	}
	if !configured["nats-url"] {
		cfg.nats = platform.Env("NEXUS_NATS_URL", "nats://localhost:4222")
	}
	for _, d := range durations {
		value, err := time.ParseDuration(*d.input)
		if err != nil {
			return cfg, fmt.Errorf("invalid --%s: %w", d.name, err)
		}
		*d.target = value
	}
	if cfg.store != "memory" && cfg.store != "postgres" {
		return cfg, errors.New("--store must be postgres or memory")
	}
	if cfg.store == "postgres" && cfg.database == "" {
		return cfg, errors.New("NEXUS_DATABASE_URL is required for the postgres store")
	}
	if cfg.workloadTokenTTL < cp.MinWorkloadTokenTTL {
		return cfg, fmt.Errorf("--workload-token-ttl must be at least %s", cp.MinWorkloadTokenTTL)
	}
	if (cfg.natsWorkloadURL == "") != (cfg.natsSigningSeed == "") || (cfg.natsWorkloadURL == "") != (cfg.natsCurveSeed == "") {
		return cfg, errors.New("per-server NATS credentials need the workload URL, the account seed file and the curve seed file together")
	}
	if cfg.natsWorkloadURL != "" && (cfg.natsSystemURL == "") == (cfg.natsSystemURLFile == "") {
		return cfg, errors.New("per-server NATS credentials need exactly one system-account URL or URL file")
	}
	if err := cfg.validateDevMode(configured["store"] && configured["database-url"]); err != nil {
		return cfg, err
	}
	if cfg.apiAddr == "" || cfg.metricsAddr == "" || cfg.nats == "" {
		return cfg, errors.New("API address, metrics address and NATS URL are required")
	}
	return cfg, nil
}

// validateDevMode requires an explicit DSN for development with PostgreSQL,
// and refuses integrations that need a Kubernetes cluster.
func (cfg config) validateDevMode(explicitDatabase bool) error {
	if cfg.kube {
		if cfg.staticCatalog != "" {
			return errors.New("--static-catalog is only valid with --kube=false")
		}
		return nil
	}
	switch {
	case cfg.store == "postgres" && !explicitDatabase:
		return errors.New("--kube=false requires --store=memory or explicit --store=postgres and --database-url")
	case cfg.natsWorkloadURL != "":
		return errors.New("per-server NATS credentials need Kubernetes and cannot be used with --kube=false")
	case cfg.snapshotMode != "disabled":
		return errors.New("--kube=false requires --snapshot-issuer=disabled")
	}
	return nil
}

func (cfg config) connectNATSSystem() (*nats.Conn, error) {
	endpoint := cfg.natsSystemURL
	if cfg.natsSystemURLFile != "" {
		raw, err := os.ReadFile(cfg.natsSystemURLFile)
		if err != nil {
			return nil, fmt.Errorf("read NATS system-account URL: %w", err)
		}
		defer clear(raw)
		endpoint = string(bytes.TrimSpace(raw))
	}
	u, err := url.Parse(endpoint)
	if err != nil || u.Hostname() == "" || (u.Scheme != "nats" && u.Scheme != "tls") {
		return nil, errors.New("invalid NATS system-account URL")
	}
	if password := os.Getenv("NEXUS_NATS_SYSTEM_PASSWORD"); u.User == nil && password != "" {
		u.User = url.UserPassword("nexus-revoker", password)
	}
	conn, err := nats.Connect(u.String(), nats.Name("nexus-workload-revoker"), nats.Timeout(2*time.Second),
		nats.RetryOnFailedConnect(true), nats.MaxReconnects(-1), nats.IgnoreAuthErrorAbort())
	if err != nil {
		return nil, errors.New("could not initialize NATS system-account connection")
	}
	return conn, nil
}

// natsAuth loads the auth callout keys when per-server NATS credentials are configured.
func (cfg config) natsAuth() (*cp.NATSAuth, error) {
	if cfg.natsWorkloadURL == "" {
		return nil, nil
	}
	signing, err := os.ReadFile(cfg.natsSigningSeed)
	if err != nil {
		return nil, fmt.Errorf("read NATS auth account seed: %w", err)
	}
	defer clear(signing)
	curve, err := os.ReadFile(cfg.natsCurveSeed)
	if err != nil {
		return nil, fmt.Errorf("read NATS auth curve seed: %w", err)
	}
	defer clear(curve)
	return cp.NewNATSAuth(cfg.natsWorkloadURL, cfg.natsAuthAccount, bytes.TrimSpace(signing), bytes.TrimSpace(curve))
}

func (cfg config) verificationKey(signingKey ed25519.PrivateKey) (ed25519.PublicKey, error) {
	if cfg.publicKeyFile != "" {
		raw, err := os.ReadFile(cfg.publicKeyFile)
		if err != nil {
			return nil, err
		}
		public, err := platform.ParseEd25519Public(raw)
		if err == nil && len(signingKey) != 0 && !bytes.Equal(public, signingKey.Public().(ed25519.PublicKey)) {
			return nil, errors.New("JWT signing and verification keys disagree")
		}
		return public, err
	}
	if len(signingKey) == 0 {
		return nil, errors.New("set NEXUS_JWT_PRIVATE_KEY_FILE or provide a verification key file")
	}
	return signingKey.Public().(ed25519.PublicKey), nil
}

func (cfg config) snapshotIssuer() (cp.SnapshotCredentialIssuer, error) {
	switch cfg.snapshotMode {
	case "disabled":
		return nil, nil
	case "shared":
		return cp.SharedSnapshotIssuer{
			AccessKeyID:     os.Getenv("NEXUS_SNAPSHOT_WRITER_ACCESS_KEY_ID"),
			SecretAccessKey: os.Getenv("NEXUS_SNAPSHOT_WRITER_SECRET_ACCESS_KEY"),
		}, nil
	case "minio":
		return cp.NewMinIOSnapshotIssuer(cfg.s3Endpoint, cfg.s3Bucket, cp.SnapshotCredentials{
			AccessKeyID:     os.Getenv("NEXUS_MINIO_ADMIN_ACCESS_KEY_ID"),
			SecretAccessKey: os.Getenv("NEXUS_MINIO_ADMIN_SECRET_ACCESS_KEY"),
		})
	case "b2":
		return cp.NewB2SnapshotIssuer(os.Getenv("NEXUS_B2_BUCKET_ID"), cp.SnapshotCredentials{
			AccessKeyID:     os.Getenv("NEXUS_B2_ADMIN_ACCESS_KEY_ID"),
			SecretAccessKey: os.Getenv("NEXUS_B2_ADMIN_SECRET_ACCESS_KEY"),
		})
	default:
		return nil, errors.New("--snapshot-issuer must be disabled, shared, minio, or b2")
	}
}
func loadSigningKey(path string) (ed25519.PrivateKey, error) {
	if path == "" {
		return nil, errors.New("set NEXUS_JWT_PRIVATE_KEY_FILE or provide a verification key file")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	defer clear(raw)
	return platform.ParseEd25519Private(raw)
}

func printToken(args []string) error {
	fs := flag.NewFlagSet("controlplane token", flag.ContinueOnError)
	path := fs.String("jwt-private-key-file", platform.Env("NEXUS_JWT_PRIVATE_KEY_FILE", ""), "Ed25519 signing key file")
	role := fs.String("role", "", "service role (admin, agent, lobby, proxy, or server)")
	subject := fs.String("subject", "", "service subject, such as proxy:edge")
	ttl := fs.Duration("ttl", 24*time.Hour, "token lifetime")
	serverUID := fs.String("server-uid", "", "bind a server token to a MinecraftServer UID like an issued workload token (development mode accepts any UID)")
	generation := fs.Int64("generation", 0, "workload revocation generation for a bound server token (must match the server's current token generation)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 0 || *ttl < time.Second {
		return errors.New("token requires a subject, role, and a lifetime of at least one second")
	}
	if *serverUID != "" && (*role != "server" || !strings.HasPrefix(*subject, "server:")) {
		return errors.New("--server-uid needs --role=server and a server:<id> subject")
	}
	if *generation < 0 || (*generation != 0 && *serverUID == "") {
		return errors.New("--generation must be non-negative and needs --server-uid")
	}
	key, err := loadSigningKey(*path)
	if err != nil {
		return err
	}
	defer clear(key)
	now := time.Now()
	token, err := platform.SignToken(key, platform.Claims{
		Subject: *subject, Role: *role, ServerUID: *serverUID, Generation: *generation,
		IssuedAt: now.Unix(), ExpiresAt: now.Add(*ttl).Unix(),
	})
	if err != nil {
		return err
	}
	_, err = fmt.Println(token)
	return err
}
