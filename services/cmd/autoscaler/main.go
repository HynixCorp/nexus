// Command autoscaler manages Nexus burst nodes across a k3s cluster.
package main

import (
	"flag"
	"fmt"
	"os"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/autoscaler"
	"k8s.io/apimachinery/pkg/runtime"
	clientgoscheme "k8s.io/client-go/kubernetes/scheme"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/healthz"
	"sigs.k8s.io/controller-runtime/pkg/log/zap"
	metrics "sigs.k8s.io/controller-runtime/pkg/metrics/server"
)

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run() error {
	var o autoscaler.Options
	var elect bool
	var addr, probes string
	ns := os.Getenv("POD_NAMESPACE")
	if ns == "" {
		ns = "nexus"
	}
	flag.StringVar(
		&o.Namespace,
		"secret-namespace",
		ns,
		"Namespace for NodePool credentials, bootstrap secrets and election lease",
	)
	flag.IntVar(&o.MaxNodes, "max-burst-nodes", 4, "Maximum total provisioned or reserved cloud nodes")
	flag.Int64Var(
		&o.MaxHourlyMilliUSD,
		"max-hourly-milliusd",
		200,
		"Maximum estimated cloud spend in thousandths of USD per hour",
	)
	flag.DurationVar(&o.Poll, "poll-interval", 30*time.Second, "Cloud and cluster inventory refresh interval")
	flag.DurationVar(
		&o.Cooldown,
		"scale-up-cooldown",
		2*time.Minute,
		"Minimum interval between new batches per pool",
	)
	flag.DurationVar(
		&o.OrphanTimeout,
		"orphan-timeout",
		20*time.Minute,
		"Join deadline and missing VM / NotReady grace interval",
	)
	flag.BoolVar(
		&o.DryRun,
		"dry-run",
		false,
		"Read inventory and log decisions without mutating workloads, pool status or cloud instances",
	)
	flag.BoolVar(&elect, "leader-elect", true, "Coordinate reconcilers using a Lease")
	flag.StringVar(&addr, "metrics-bind-address", ":9090", "Prometheus listen address")
	flag.StringVar(&probes, "health-probe-bind-address", ":8081", "Health and readiness listen address")
	flag.Parse()
	ctrl.SetLogger(zap.New())
	scheme := runtime.NewScheme()
	if err := clientgoscheme.AddToScheme(scheme); err != nil {
		return err
	}
	if err := api.AddToScheme(scheme); err != nil {
		return err
	}
	m, err := ctrl.NewManager(
		ctrl.GetConfigOrDie(),
		ctrl.Options{
			Scheme:                  scheme,
			Metrics:                 metrics.Options{BindAddress: addr},
			HealthProbeBindAddress:  probes,
			LeaderElection:          elect,
			LeaderElectionNamespace: o.Namespace,
			LeaderElectionID:        "nexus-autoscaler",
		},
	)
	if err != nil {
		return err
	}
	if err = autoscaler.Setup(m, o); err != nil {
		return err
	}
	if err = m.AddHealthzCheck("healthz", healthz.Ping); err != nil {
		return err
	}
	if err = m.AddReadyzCheck("readyz", healthz.Ping); err != nil {
		return err
	}
	return m.Start(ctrl.SetupSignalHandler())
}
