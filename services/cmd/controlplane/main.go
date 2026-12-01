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
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/errgroup"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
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
	kube, catalog, lease, err := kubernetes(cfg)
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
		log.Warn("shared snapshot writer is enabled; snapshot workloads share all permissions of the configured writer")
	}
	service.UseCredentialIssuance(signingKey, issuer)
	extensions, err := configureExtensions(init, pool, service, key, log)
	if err != nil {
		return err
	}
	defer clear(extensions.webKey)
	return serve(ctx, cfg, service, catalog, lease, bus, key, extensions, log)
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

func serve(ctx context.Context, cfg config, service *cp.Service, catalog cache.Cache, lease *resourcelock.LeaseLock, bus *cp.NATSBus, key ed25519.PublicKey, extensions extensions, log *slog.Logger) error {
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
	var synced atomic.Bool
	group.Go(func() error { return catalog.Start(ctx) })
	group.Go(func() error {
		if !toolscache.WaitForCacheSync(ctx.Done(), templateInformer.HasSynced, serverInformer.HasSynced, fleetInformer.HasSynced) {
			return nil
		}
		synced.Store(true)
		defer synced.Store(false)
		return cp.RunLeader(ctx, leaderelection.LeaderElectionConfig{
			Lock: lease, LeaseDuration: 8 * time.Second, RenewDeadline: 5 * time.Second, RetryPeriod: time.Second,
			Name: cfg.leaseName,
		}, func(leader context.Context) error {
			log.Info("acquired control-plane worker lease", "lease", cfg.leaseName)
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
			extensions.start(leader, workers, bus, log)
			return workers.Wait()
		})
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
	log.Info("starting control plane", "version", platform.Version(), "namespace", cfg.Namespace,
		"api_addr", cfg.apiAddr, "metrics_addr", cfg.metricsAddr, "store", cfg.store)
	return group.Wait()
}
