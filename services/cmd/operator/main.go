// Command operator manages the runtime and warm fleets of Nexus game servers.
package main

import (
	"cmp"
	"context"
	"flag"
	"fmt"
	"net/url"
	"os"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/operator"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	"k8s.io/apimachinery/pkg/runtime"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/cache"
	"sigs.k8s.io/controller-runtime/pkg/client"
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
	flag.StringVar(&namespace, "namespace", cmp.Or(os.Getenv("NEXUS_NAMESPACE"), os.Getenv("WATCH_NAMESPACE")), "Namespace to watch (empty watches all)")
	flag.StringVar(&leaseNamespace, "leader-election-namespace", os.Getenv("POD_NAMESPACE"), "Namespace for the leader Lease")
	flag.BoolVar(&leader, "leader-elect", true, "Enable Lease-based leader election")
	flag.IntVar(&workers, "max-concurrent-reconciles", 4, "Workers per controller")
	flag.StringVar(&metricsAddr, "metrics-bind-address", ":8080", "Metrics listen address")
	flag.StringVar(&healthAddr, "health-probe-bind-address", ":8081", "Health and readiness listen address")
	flag.StringVar(&cfg.Secret, "platform-secret", cmp.Or(os.Getenv("NEXUS_RUNTIME_SECRET"), os.Getenv("NEXUS_PLATFORM_SECRET"), "nexus-runtime"), "Platform Secret in each server namespace")
	flag.StringVar(&cfg.DataSize, "data-size-limit", cmp.Or(os.Getenv("NEXUS_DATA_SIZE"), "10Gi"), "Maximum /data emptyDir size")
	flag.StringVar(&cfg.ControlPlaneURL, "controlplane-url", cmp.Or(os.Getenv("NEXUS_CONTROLPLANE_URL"), "http://nexus-controlplane:8080"), "Control plane URL for game pods")
	flag.StringVar(&cfg.NATSURL, "nats-url", cmp.Or(os.Getenv("NEXUS_NATS_URL"), "nats://nexus-nats:4222"), "NATS URL for game pods")
	flag.StringVar(&cfg.NATSSecret, "nats-secret", os.Getenv("NEXUS_NATS_SECRET"), "Secret containing the game pod NATS URL")
	flag.StringVar(&cfg.LobbyNATSSecret, "lobby-nats-secret", os.Getenv("NEXUS_LOBBY_NATS_SECRET"), "Secret containing the lobby NATS URL (uses the NATS Secret key)")
	flag.StringVar(&cfg.OfficialNATSSecret, "official-nats-secret", os.Getenv("NEXUS_OFFICIAL_NATS_SECRET"), "Secret containing the moderation-enabled official game pod NATS URL")
	flag.StringVar(&cfg.NATSKey, "nats-secret-key", cmp.Or(os.Getenv("NEXUS_NATS_SECRET_KEY"), "NEXUS_NATS_URL"), "NATS URL key in the NATS Secret")
	wait, err := time.ParseDuration(cmp.Or(os.Getenv("NEXUS_CREDENTIAL_WAIT"), "60s"))
	if err != nil {
		return fmt.Errorf("NEXUS_CREDENTIAL_WAIT: %w", err)
	}
	flag.DurationVar(&cfg.CredentialWait, "credential-wait", wait, "Wait for issued workload credentials before warning (Snapshot pods continue waiting)")
	flag.StringVar(&cfg.SnapshotWriterSecret, "snapshot-writer-secret", os.Getenv("NEXUS_SNAPSHOT_WRITER_SECRET"), "World writer Secret name; {serverID} expands to the server ID")
	flag.StringVar(&cfg.TemplateReaderSecret, "template-reader-secret", os.Getenv("NEXUS_TEMPLATE_READER_SECRET"), "Secret containing read-only template storage credentials")
	flag.StringVar(&cfg.S3Endpoint, "s3-endpoint", os.Getenv("NEXUS_S3_ENDPOINT"), "S3-compatible endpoint")
	flag.StringVar(&cfg.S3Bucket, "s3-bucket", os.Getenv("NEXUS_S3_BUCKET"), "Snapshot and template bucket")
	flag.StringVar(&cfg.S3Region, "s3-region", cmp.Or(os.Getenv("NEXUS_S3_REGION"), "us-east-1"), "S3 signing region")
	logging := zap.Options{}
	logging.BindFlags(flag.CommandLine)
	flag.Parse()
	ctrl.SetLogger(zap.New(zap.UseFlagOptions(&logging)))
	if cfg.CredentialWait < 0 {
		return fmt.Errorf("credential-wait must be nonnegative")
	}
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
	if err := resolveNATSSecret(mgr.GetAPIReader(), &cfg); err != nil {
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

// Preserve a Secret reference injected into the operator by Helm when the URL
// includes credentials. Never copy those credentials into a game Pod manifest.
func resolveNATSSecret(reader client.Reader, cfg *operator.PodConfig) error {
	if cfg.NATSSecret != "" {
		cfg.NATSURL = ""
		return nil
	}
	u, err := url.Parse(cfg.NATSURL)
	if err != nil {
		return fmt.Errorf("invalid NATS URL; use --nats-secret for credentialed endpoints")
	}
	if u.User == nil {
		return nil
	}
	name, _ := os.Hostname()
	ns := os.Getenv("POD_NAMESPACE")
	if name != "" && ns != "" {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		pod := &core.Pod{}
		if err := reader.Get(ctx, client.ObjectKey{Name: name, Namespace: ns}, pod); err != nil {
			return fmt.Errorf("read operator Pod to locate NATS Secret: %w", err)
		}
		for _, container := range pod.Spec.Containers {
			if container.Name != "operator" {
				continue
			}
			for _, e := range container.Env {
				if e.Name == "NEXUS_NATS_URL" && e.ValueFrom != nil && e.ValueFrom.SecretKeyRef != nil {
					ref := e.ValueFrom.SecretKeyRef
					cfg.NATSSecret = ref.Name
					cfg.NATSKey = ref.Key
					cfg.NATSURL = ""
					return nil
				}
			}
		}
	}
	return fmt.Errorf("a credentialed NATS URL requires --nats-secret or an operator NEXUS_NATS_URL secretKeyRef")
}
