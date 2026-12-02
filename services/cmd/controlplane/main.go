// Command controlplane serves the Nexus networking APIs and reconciliation workers.
package main

import (
	"context"
	"crypto/ed25519"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats.go"
	"golang.org/x/sync/errgroup"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/labels"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/client-go/kubernetes/typed/coordination/v1"
	toolscache "k8s.io/client-go/tools/cache"
	"k8s.io/client-go/tools/clientcmd"
	"k8s.io/client-go/tools/leaderelection"
	"k8s.io/client-go/tools/leaderelection/resourcelock"
	"sigs.k8s.io/controller-runtime/pkg/cache"
	"sigs.k8s.io/controller-runtime/pkg/client"
	kubeconfig "sigs.k8s.io/controller-runtime/pkg/client/config"
)

func main() {
	log := platform.Logger("controlplane")
	if err := run(os.Args[1:], log); err != nil && !errors.Is(err, flag.ErrHelp) {
		log.Error("control plane stopped", "error", err)
		os.Exit(1)
	}
}

func run(args []string, log *slog.Logger) error {
	if len(args) == 1 && args[0] == "--version" {
		_, err := fmt.Println(platform.Version())
		return err
	}
	if len(args) > 0 && args[0] == "token" {
		return printToken(args[1:])
	}
	if len(args) > 0 && args[0] == "nats-keys" {
		return generateNATSKeys(args[1:], os.Stdout)
	}
	cfg, err := parseConfig(args)
	if err != nil {
		return err
	}
	var signingKey ed25519.PrivateKey
	if cfg.privateKeyFile != "" {
		signingKey, err = loadSigningKey(cfg.privateKeyFile)
		if err != nil {
			return fmt.Errorf("load JWT signing key: %w", err)
		}
		defer clear(signingKey)
	}
	key, err := cfg.verificationKey(signingKey)
	if err != nil {
		return fmt.Errorf("load JWT verification key: %w", err)
	}
	ctx, stop := platform.SignalContext()
	defer stop()

	// Probes answer from the first moment: a dependency that is still starting
	// leaves the process alive and unready instead of restarting it.
	gate := new(startupGate)
	httpAPI := &http.Server{
		Addr: cfg.apiAddr, Handler: gate,
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, IdleTimeout: time.Minute,
		Protocols: new(http.Protocols),
	}
	httpAPI.Protocols.SetHTTP1(true)
	httpAPI.Protocols.SetUnencryptedHTTP2(true)
	group, ctx := errgroup.WithContext(ctx)
	group.Go(func() error { return platform.ServeHTTP(ctx, httpAPI) })
	group.Go(func() error { return platform.ServeHTTP(ctx, platform.MetricsServer(cfg.metricsAddr)) })
	group.Go(func() error { return start(ctx, cfg, signingKey, key, gate, log) })
	return group.Wait()
}

// start connects the control plane's dependencies, then serves until ctx ends.
func start(ctx context.Context, cfg config, signingKey ed25519.PrivateKey, key ed25519.PublicKey, gate *startupGate, log *slog.Logger) error {
	var store cp.Store
	var pool *pgxpool.Pool
	if cfg.store == "memory" {
		store = cp.NewMemoryStore()
	} else {
		gate.waitingFor("PostgreSQL")
		open, cancel := context.WithTimeout(ctx, time.Minute)
		defer cancel()
		var err error
		pool, err = platform.OpenPostgres(open, cfg.database)
		if err != nil {
			return fmt.Errorf("open control-plane database: %w", err)
		}
		defer pool.Close()
		store, err = cp.NewPostgresStore(open, pool)
		if err != nil {
			return err
		}
	}
	gate.waitingFor("NATS JetStream")
	conn, bus, err := connectBus(ctx, cfg.nats, natsRetry, log)
	if err != nil {
		return err
	}
	defer conn.Close()
	gate.waitingFor("Kubernetes")
	init, cancelInit := context.WithTimeout(ctx, time.Minute)
	defer cancelInit()
	var kube client.Client
	var reader client.Reader
	var catalog informerSource
	var campaign leaderCampaign
	if cfg.kube {
		cluster, informers, lease, err := kubernetes(cfg)
		if err != nil {
			return err
		}
		kube, reader, catalog, campaign = cluster, informers, informers, leaseCampaign(cfg, lease, log)
	} else {
		dev, err := developmentCatalog(cfg, log)
		if err != nil {
			return err
		}
		kube, reader, catalog, campaign = dev, dev, dev, singleProcessLeader(log)
	}
	service, err := cp.NewService(cfg.Config, store, kube, bus, log)
	if err != nil {
		return err
	}
	service.UseCatalogCache(reader)
	if err := service.UseOfficialServers(os.Getenv("NEXUS_OFFICIAL_SERVERS")); err != nil {
		return err
	}
	if !cfg.kube {
		service.AcceptUnboundWorkloadTokens()
	}
	issuer, err := cfg.snapshotIssuer()
	if err != nil {
		return err
	}
	if cfg.snapshotMode == "shared" {
		log.Warn("shared snapshot writer is enabled; snapshot workloads share all permissions of the configured writer")
	}
	service.UseCredentialIssuance(signingKey, issuer)
	if err := service.UseWorkloadTokenTTL(cfg.workloadTokenTTL); err != nil {
		return err
	}
	auth, err := cfg.natsAuth()
	if err != nil {
		return err
	}
	var system *nats.Conn
	if auth != nil {
		defer auth.Close()
		service.UseNATSAuth(auth)
		system, err = cfg.connectNATSSystem()
		if err != nil {
			return err
		}
		defer system.Close()
	}
	if err := configureHosting(service, conn); err != nil {
		return err
	}
	extensions, err := configureExtensions(init, pool, service, key, log)
	if err != nil {
		return err
	}
	defer clear(extensions.webKey)
	if err := extensions.configureSocial(init, pool, bus, log); err != nil {
		return err
	}
	if err := extensions.configureProgression(init, pool, cfg.Config); err != nil {
		return err
	}
	if err := extensions.configureGrowth(init, pool, bus, log); err != nil {
		return err
	}
	if err := extensions.configureTournaments(init, pool, bus); err != nil {
		return err
	}
	return serve(ctx, cfg, service, catalog, campaign, bus, conn, system, key, extensions, gate, log)
}

// informerSource is the part of controller-runtime's cache.Cache that serve
// uses. The development mode supplies an in-memory implementation.
type informerSource interface {
	GetInformer(ctx context.Context, obj client.Object, opts ...cache.InformerGetOption) (cache.Informer, error)
	Start(ctx context.Context) error
}

// leaderCampaign runs the leader-only workers while this process may act as
// the leader, and returns when ctx ends or the workers fail.
type leaderCampaign func(ctx context.Context, run func(leader context.Context) error) error

// leaseCampaign runs the workers only while this replica holds the Lease.
func leaseCampaign(cfg config, lease *resourcelock.LeaseLock, log *slog.Logger) leaderCampaign {
	return func(ctx context.Context, run func(context.Context) error) error {
		return cp.RunLeader(ctx, leaderelection.LeaderElectionConfig{
			Lock: lease, LeaseDuration: 8 * time.Second, RenewDeadline: 5 * time.Second, RetryPeriod: time.Second,
			Name: cfg.leaseName,
		}, func(leader context.Context) error {
			log.Info("acquired control-plane worker lease", "lease", cfg.leaseName)
			return run(leader)
		})
	}
}

// natsRetry bounds the delay between attempts to reach the broker at startup.
var natsRetry = retryPolicy{initial: 500 * time.Millisecond, limit: 15 * time.Second, attempt: 30 * time.Second}

type retryPolicy struct {
	// initial doubles after each failure up to limit.
	initial, limit time.Duration
	// attempt bounds one connection and JetStream provisioning attempt.
	attempt time.Duration
}

// connectBus waits for the broker and its JetStream resources. Failures are
// retried with a capped backoff until ctx ends, so a broker that is still
// starting does not crash-loop the control plane. A malformed URL is permanent.
func connectBus(ctx context.Context, urls string, retry retryPolicy, log *slog.Logger) (*nats.Conn, *cp.NATSBus, error) {
	var secrets []string
	for _, raw := range strings.Split(urls, ",") {
		u, err := url.Parse(strings.TrimSpace(raw))
		if err != nil || u.Host == "" {
			return nil, nil, errors.New("the configured NATS URL is invalid")
		}
		if password, ok := u.User.Password(); ok && password != "" {
			secrets = append(secrets, password)
		}
	}
	delay := retry.initial
	for attempt := 1; ; attempt++ {
		conn, bus, err := openBus(ctx, urls, retry.attempt, log)
		if err == nil {
			if attempt > 1 {
				log.Info("connected to NATS JetStream", "attempts", attempt)
			}
			return conn, bus, nil
		}
		if ctx.Err() != nil {
			return nil, nil, ctx.Err()
		}
		reason := err.Error()
		for _, secret := range secrets {
			reason = strings.ReplaceAll(reason, secret, "REDACTED")
		}
		log.Warn("NATS JetStream is not ready; the control plane stays unready and retries",
			"attempt", attempt, "retry_in", delay.String(), "error", reason)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil, nil, ctx.Err()
		case <-timer.C:
		}
		delay = min(2*delay, retry.limit)
	}
}

func openBus(ctx context.Context, urls string, limit time.Duration, log *slog.Logger) (*nats.Conn, *cp.NATSBus, error) {
	conn, err := platform.ConnectNATS(urls, "nexus-controlplane")
	if err != nil {
		return nil, nil, err
	}
	attempt, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	bus, err := cp.NewNATSBus(attempt, conn, log)
	if err != nil {
		conn.Close()
		return nil, nil, err
	}
	return conn, bus, nil
}

// startupGate answers probes while dependencies come up and hands every
// request to the API handler once it is installed.
type startupGate struct {
	handler atomic.Pointer[http.Handler]
	waiting atomic.Pointer[string]
}

func (g *startupGate) waitingFor(dependency string) { g.waiting.Store(&dependency) }

func (g *startupGate) ready(handler http.Handler) { g.handler.Store(&handler) }

func (g *startupGate) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if handler := g.handler.Load(); handler != nil {
		(*handler).ServeHTTP(w, r)
		return
	}
	if r.Method == http.MethodGet && r.URL.Path == "/healthz" {
		fmt.Fprintln(w, "ok")
		return
	}
	message := "control plane is starting"
	if dependency := g.waiting.Load(); dependency != nil {
		message += ": waiting for " + *dependency
	}
	w.Header().Set("Retry-After", "5")
	http.Error(w, message, http.StatusServiceUnavailable)
}

func kubernetes(cfg config) (client.Client, cache.Cache, *resourcelock.LeaseLock, error) {
	rest, err := kubeconfig.GetConfigWithContext("")
	if cfg.kubeconfig != "" {
		rest, err = clientcmd.BuildConfigFromFlags("", cfg.kubeconfig)
	}
	if err != nil {
		return nil, nil, nil, fmt.Errorf("load Kubernetes configuration: %w", err)
	}
	scheme := runtime.NewScheme()
	if err := api.AddToScheme(scheme); err != nil {
		return nil, nil, nil, err
	}
	if err := core.AddToScheme(scheme); err != nil {
		return nil, nil, nil, err
	}
	kube, err := client.New(rest, client.Options{Scheme: scheme})
	if err != nil {
		return nil, nil, nil, err
	}
	catalog, err := cache.New(rest, cache.Options{
		Scheme: scheme, DefaultNamespaces: map[string]cache.Config{cfg.Namespace: {}},
		DefaultTransform: cache.TransformStripManagedFields(), ReaderFailOnMissingInformer: true,
		ByObject: map[client.Object]cache.ByObject{
			&core.Secret{}: {Label: labels.SelectorFromSet(labels.Set{cp.NATSWorkloadSecretLabel: "true"})},
		},
	})
	if err != nil {
		return nil, nil, nil, err
	}
	coordination, err := v1.NewForConfig(rest)
	if err != nil {
		return nil, nil, nil, err
	}
	host, _ := os.Hostname()
	lease := &resourcelock.LeaseLock{
		LeaseMeta: metav1.ObjectMeta{Name: cfg.leaseName, Namespace: cfg.Namespace},
		Client:    coordination, LockConfig: resourcelock.ResourceLockConfig{Identity: host + "_" + uuid.NewString()},
	}
	return kube, catalog, lease, nil
}

func serve(ctx context.Context, cfg config, service *cp.Service, catalog informerSource, campaign leaderCampaign, bus *cp.NATSBus, conn, system *nats.Conn, key ed25519.PublicKey, extensions extensions, gate *startupGate, log *slog.Logger) error {
	group, ctx := errgroup.WithContext(ctx)
	templateInformer, err := catalog.GetInformer(ctx, &api.ServerTemplate{}, cache.BlockUntilSynced(false))
	if err != nil {
		return err
	}
	serverInformer, err := catalog.GetInformer(ctx, &api.MinecraftServer{}, cache.BlockUntilSynced(false))
	if err != nil {
		return err
	}
	fleetInformer, err := catalog.GetInformer(ctx, &api.ServerFleet{}, cache.BlockUntilSynced(false))
	if err != nil {
		return err
	}
	checks := []toolscache.InformerSynced{templateInformer.HasSynced, serverInformer.HasSynced, fleetInformer.HasSynced}
	if system != nil {
		secretInformer, err := catalog.GetInformer(ctx, &core.Secret{}, cache.BlockUntilSynced(false))
		if err != nil {
			return err
		}
		checks = append(checks, secretInformer.HasSynced)
		group.Go(func() error {
			if !toolscache.WaitForCacheSync(ctx.Done(), serverInformer.HasSynced, secretInformer.HasSynced) {
				return nil
			}
			for ctx.Err() == nil {
				stop, err := service.StartNATSAuth(ctx, conn)
				if err == nil {
					log.Info("answering per-server NATS authorization requests")
					<-ctx.Done()
					stop()
					break
				}
				log.Warn("NATS auth subscription will retry", "error", err)
				select {
				case <-ctx.Done():
				case <-time.After(time.Second):
				}
			}
			return nil
		})
	}
	var synced atomic.Bool
	group.Go(func() error { return catalog.Start(ctx) })
	group.Go(func() error {
		if !toolscache.WaitForCacheSync(ctx.Done(), checks...) {
			return nil
		}
		synced.Store(true)
		defer synced.Store(false)
		return campaign(ctx, func(leader context.Context) error {
			service.ResetCredentialQueue()
			templates, err := templateInformer.AddEventHandler(service.TemplateEvents(leader))
			if err != nil {
				return err
			}
			defer templateInformer.RemoveEventHandler(templates)
			if !toolscache.WaitForCacheSync(leader.Done(), templates.HasSynced) {
				return nil
			}
			servers, err := serverInformer.AddEventHandler(service.ServerEvents(leader))
			if err != nil {
				return err
			}
			defer serverInformer.RemoveEventHandler(servers)
			if !toolscache.WaitForCacheSync(leader.Done(), servers.HasSynced) {
				return nil
			}
			startup, cancel := context.WithTimeout(leader, 15*time.Second)
			err = service.ReconcileCatalog(startup)
			cancel()
			if err != nil {
				return err
			}
			workers, leader := errgroup.WithContext(leader)
			workers.Go(func() error { return service.Run(leader) })
			if system != nil {
				workers.Go(func() error { return service.RunNATSRevocation(leader, system) })
			}
			extensions.start(leader, workers, bus, conn, key, log)
			return workers.Wait()
		})
	})
	if extensions.growth != nil {
		group.Go(func() error { return extensions.growth.RunVotifier(ctx) })
	}
	group.Go(func() error { return bus.Run(ctx, service, key) })
	gate.ready(extensions.handler(service, key, synced.Load, log))
	log.Info("starting control plane", "version", platform.Version(), "namespace", cfg.Namespace,
		"api_addr", cfg.apiAddr, "metrics_addr", cfg.metricsAddr, "store", cfg.store, "kubernetes", cfg.kube)
	return group.Wait()
}
