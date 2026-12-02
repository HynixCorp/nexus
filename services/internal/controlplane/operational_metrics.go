package controlplane

import (
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
)

var assignmentWait = promauto.NewHistogram(prometheus.HistogramOpts{
	Name:    "nexus_matchmaking_assignment_wait_seconds",
	Help:    "Time from ticket enqueue to committed assignment, excluding publication retries.",
	Buckets: []float64{1, 5, 10, 30, 60, 120, 300},
})
var oldestWait = promauto.NewGauge(prometheus.GaugeOpts{
	Name: "nexus_matchmaking_oldest_wait_seconds", Help: "Age of oldest unassigned ticket at the latest matchmaking tick.",
})
var domainProofFailures = promauto.NewCounterVec(prometheus.CounterOpts{
	Name: "nexus_domain_proof_failures_total", Help: "Unproven DNS claims and definitive route revalidation mismatches.",
}, []string{"stage"})

func init() {
	domainProofFailures.WithLabelValues("claim")
	domainProofFailures.WithLabelValues("revalidation")
}
