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
	"os"
	"sync/atomic"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	cp "github.com/InfinityZ25/nexus/services/internal/controlplane"
	"github.com/InfinityZ25/nexus/services/internal/platform"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/errgroup"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/runtime"
	toolscache "k8s.io/client-go/tools/cache"
	"k8s.io/client-go/tools/clientcmd"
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
	init, cancelInit := context.WithTimeout(ctx, time.Minute)
	defer cancelInit()

	var store cp.Store
	var pool *pgxpool.Pool
	if cfg.store == "memory" {
		store = cp.NewMemoryStore()
	} else {
		pool, err = platform.OpenPostgres(init, cfg.database)
		if err != nil {
			return fmt.Errorf("open control-plane database: %w", err)
		}
		defer pool.Close()
		store, err = cp.NewPostgresStore(init, pool)
		if err != nil {
			return err
		}
	}
	conn, err := platform.ConnectNATS(cfg.nats, "nexus-controlplane")
	if err != nil {
		return errors.New("could not connect to NATS with the configured URL")
	}
	defer conn.Close()
	bus, err := cp.NewNATSBus(init, conn, log)
	if err != nil {
		return err
	}
	kube, catalog, err := kubernetes(cfg)
	if err != nil {
		return err
	}
	service, err := cp.NewService(cfg.Config, store, kube, bus, log)
	if err != nil {
		return err
	}
	service.UseCatalogCache(catalog)
	issuer, err := cfg.snapshotIssuer()
	if err != nil {
		return err
	}
	if cfg.snapshotMode == "shared" {
		log.Warn("shared snapshot writer is enabled; every snapshot workload receives bucket-wide write access within its configured IAM policy")
	}
	service.UseCredentialIssuance(signingKey, issuer)
	extensions, err := configureExtensions(init, pool, service, key, log)
	if err != nil {
		return err
	}
	defer clear(extensions.webKey)
	return serve(ctx, cfg, service, catalog, bus, key, extensions, log)
}

func kubernetes(cfg config) (client.Client, cache.Cache, error) {
	var kube client.Client
	rest, err := kubeconfig.GetConfigWithContext("")
	if cfg.kubeconfig != "" {
		rest, err = clientcmd.BuildConfigFromFlags("", cfg.kubeconfig)
	}
	if err != nil {
		return kube, nil, fmt.Errorf("load Kubernetes configuration: %w", err)
	}
	scheme := runtime.NewScheme()
	if err := api.AddToScheme(scheme); err != nil {
		return kube, nil, err
	}
	if err := core.AddToScheme(scheme); err != nil {
		return kube, nil, err
	}
	kube, err = client.New(rest, client.Options{Scheme: scheme})
	if err != nil {
		return nil, nil, err
	}
	catalog, err := cache.New(rest, cache.Options{
		Scheme: scheme, DefaultNamespaces: map[string]cache.Config{cfg.Namespace: {}},
		DefaultTransform: cache.TransformStripManagedFields(), ReaderFailOnMissingInformer: true,
	})
	return kube, catalog, err
}

func serve(ctx context.Context, cfg config, service *cp.Service, catalog cache.Cache, bus *cp.NATSBus, key ed25519.PublicKey, extensions extensions, log *slog.Logger) error {
	group, ctx := errgroup.WithContext(ctx)
	templateInformer, err := catalog.GetInformer(ctx, &api.ServerTemplate{}, cache.BlockUntilSynced(false))
	if err != nil {
		return err
	}
	templates, err := templateInformer.AddEventHandler(service.TemplateEvents(ctx))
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
	var synced atomic.Bool
	group.Go(func() error { return catalog.Start(ctx) })
	group.Go(func() error {
		if !toolscache.WaitForCacheSync(ctx.Done(), templates.HasSynced, fleetInformer.HasSynced) {
			return nil
		}
		servers, err := serverInformer.AddEventHandler(service.ServerEvents(ctx))
		if err != nil {
			return err
		}
		if !toolscache.WaitForCacheSync(ctx.Done(), servers.HasSynced) {
			return nil
		}
		startup, cancel := context.WithTimeout(ctx, 15*time.Second)
		err = service.ReconcileCatalog(startup)
		cancel()
		if err != nil {
			return err
		}
		synced.Store(true)
		defer synced.Store(false)
		return service.Run(ctx)
	})
	group.Go(func() error { return bus.Run(ctx, service) })
	httpAPI := &http.Server{
		Addr: cfg.apiAddr, Handler: extensions.handler(service, key, synced.Load, log),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, IdleTimeout: time.Minute,
		Protocols: new(http.Protocols),
	}
	httpAPI.Protocols.SetHTTP1(true)
	httpAPI.Protocols.SetUnencryptedHTTP2(true)
	group.Go(func() error { return platform.ServeHTTP(ctx, httpAPI) })
	group.Go(func() error { return platform.ServeHTTP(ctx, platform.MetricsServer(cfg.metricsAddr)) })
	extensions.start(ctx, group, bus, log)
	log.Info("starting control plane", "version", platform.Version(), "namespace", cfg.Namespace,
		"api_addr", cfg.apiAddr, "metrics_addr", cfg.metricsAddr, "store", cfg.store)
	return group.Wait()
}
