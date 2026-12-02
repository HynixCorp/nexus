package autoscaler

import (
	"testing"

	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func TestConfiguredSpendCapMetric(t *testing.T) {
	for _, cap := range []int64{300, 0} {
		publish(nil, cap)
		if got := metricValue(t, spendCap); got != float64(cap) {
			t.Fatalf("spend cap %v, want %d", got, cap)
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
