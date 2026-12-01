package autoscaler

import (
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/prometheus/client_golang/prometheus"
	"sigs.k8s.io/controller-runtime/pkg/metrics"
)

var nodeCount = prometheus.NewGaugeVec(
	prometheus.GaugeOpts{
		Name: "nexus_autoscaler_nodes",
		Help: "Observed or reserved nodes by pool and lifecycle state.",
	},
	[]string{"pool", "state"},
)

var cost = prometheus.NewGaugeVec(
	prometheus.GaugeOpts{
		Name: "nexus_autoscaler_estimated_hourly_milliusd",
		Help: "Reserved or observed cloud nodes times the configured hourly price.",
	},
	[]string{"pool"},
)

var latency = prometheus.NewHistogramVec(
	prometheus.HistogramOpts{
		Name:    "nexus_autoscaler_provision_seconds",
		Help:    "Time from reservation to the ready transition.",
		Buckets: []float64{30, 60, 120, 180, 300, 600, 900, 1800},
	},
	[]string{"pool"},
)

func init() { metrics.Registry.MustRegister(nodeCount, cost, latency) }

func publish(views []*poolView) {
	nodeCount.Reset()
	cost.Reset()
	for _, v := range views {
		for _, s := range v.status.Nodes {
			nodeCount.WithLabelValues(v.pool.Name, s.State).Inc()
		}
		price := int64(v.pool.Spec.HourlyCostMilliUSD)
		if v.pool.Spec.Provider == api.ProviderStatic {
			price = 0
		}
		cost.WithLabelValues(v.pool.Name).Set(float64(int64(len(v.status.Nodes)) * price))
	}
}
