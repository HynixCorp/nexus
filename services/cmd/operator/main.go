// Command operator manages the runtime and warm fleets of Nexus game servers.
package main

import (
	"cmp"
	"flag"
	"fmt"
	"os"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/operator"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	"k8s.io/apimachinery/pkg/runtime"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/cache"
	"sigs.k8s.io/controller-runtime/pkg/healthz"
	"sigs.k8s.io/controller-runtime/pkg/log/zap"
	metrics "sigs.k8s.io/controller-runtime/pkg/metrics/server"
)

func main() {
	if err := run(); err != nil {
		ctrl.Log.WithName("operator").Error(err, "operator stopped")
		os.Exit(1)
	}
}

func run() error {
	var cfg operator.PodConfig
	var namespace, leaseNamespace, metricsAddr, healthAddr string
	var workers int
	var leader bool
	flag.StringVar(&namespace, "namespace", os.Getenv("WATCH_NAMESPACE"), "Namespace to watch (empty watches all)")
	flag.StringVar(&leaseNamespace, "leader-election-namespace", os.Getenv("POD_NAMESPACE"), "Namespace for the leader Lease")
	flag.BoolVar(&leader, "leader-elect", true, "Enable Lease-based leader election")
	flag.IntVar(&workers, "max-concurrent-reconciles", 4, "Workers per controller")
	flag.StringVar(&metricsAddr, "metrics-bind-address", ":8080", "Metrics listen address")
	flag.StringVar(&healthAddr, "health-probe-bind-address", ":8081", "Health and readiness listen address")
	flag.StringVar(&cfg.Secret, "platform-secret", cmp.Or(os.Getenv("NEXUS_PLATFORM_SECRET"), "nexus-platform"), "Platform Secret in each server namespace")
	flag.StringVar(&cfg.DataSize, "data-size-limit", "20Gi", "Maximum /data emptyDir size")
	flag.StringVar(&cfg.ControlPlaneURL, "controlplane-url", cmp.Or(os.Getenv("NEXUS_CONTROLPLANE_URL"), "http://nexus-controlplane:8080"), "Control plane URL for game pods")
	flag.StringVar(&cfg.NATSURL, "nats-url", cmp.Or(os.Getenv("NEXUS_NATS_URL"), "nats://nats:4222"), "NATS URL for game pods")
	flag.StringVar(&cfg.S3Endpoint, "s3-endpoint", os.Getenv("NEXUS_S3_ENDPOINT"), "S3-compatible endpoint")
	flag.StringVar(&cfg.S3Bucket, "s3-bucket", os.Getenv("NEXUS_S3_BUCKET"), "Snapshot and template bucket")
	flag.StringVar(&cfg.S3Region, "s3-region", cmp.Or(os.Getenv("NEXUS_S3_REGION"), "us-east-1"), "S3 signing region")
	logging := zap.Options{}
	logging.BindFlags(flag.CommandLine)
	flag.Parse()
	ctrl.SetLogger(zap.New(zap.UseFlagOptions(&logging)))
	if workers < 1 {
		return fmt.Errorf("max-concurrent-reconciles must be positive")
	}
	if size, err := resource.ParseQuantity(cfg.DataSize); err != nil || size.Sign() <= 0 {
		return fmt.Errorf("invalid data-size-limit %q", cfg.DataSize)
	}
	scheme := runtime.NewScheme()
	for _, register := range []func(*runtime.Scheme) error{core.AddToScheme, rbac.AddToScheme, api.AddToScheme} {
		if err := register(scheme); err != nil {
			return err
		}
	}
	opts := ctrl.Options{Scheme: scheme, Metrics: metrics.Options{BindAddress: metricsAddr}, HealthProbeBindAddress: healthAddr, LeaderElection: leader, LeaderElectionID: "nexus-operator.nexus.jcedeno.us", LeaderElectionNamespace: cmp.Or(leaseNamespace, namespace)}
	if namespace != "" {
		opts.Cache.DefaultNamespaces = map[string]cache.Config{namespace: {}}
	}
	kube, err := ctrl.GetConfig()
	if err != nil {
		return err
	}
	mgr, err := ctrl.NewManager(kube, opts)
	if err != nil {
		return err
	}
	if err := operator.Setup(mgr, cfg, workers); err != nil {
		return err
	}
	if err := mgr.AddHealthzCheck("ping", healthz.Ping); err != nil {
		return err
	}
	if err := mgr.AddReadyzCheck("ping", healthz.Ping); err != nil {
		return err
	}
	return mgr.Start(ctrl.SetupSignalHandler())
}
