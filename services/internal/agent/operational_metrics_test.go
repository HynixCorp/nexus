package agent

import (
	"errors"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func TestSnapshotOutcomeMetrics(t *testing.T) {
	m := newMetrics(&localService{})
	m.record("backup", time.Now(), 0, errors.New("barrier failed"))
	m.record("backup", time.Now(), 64, nil)
	for _, result := range []string{"success", "failure"} {
		if n := metricValue(t, m.outcomes.WithLabelValues("backup", result)); n != 1 {
			t.Fatalf("%s = %v", result, n)
		}
	}
}

func metricValue(t *testing.T, metric prometheus.Metric) float64 {
	t.Helper()
	sample := new(dto.Metric)
	if err := metric.Write(sample); err != nil {
		t.Fatal(err)
	}
	if sample.Counter != nil {
		return sample.Counter.GetValue()
	}
	return sample.Gauge.GetValue()
}
