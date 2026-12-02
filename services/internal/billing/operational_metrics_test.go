package billing

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func TestWebhookResponseMetrics(t *testing.T) {
	stripe := fakeAdapter(t, &testStore{}, nil)
	counter := webhookRequests.WithLabelValues("400")
	before := metricValue(t, counter)
	stripe.Webhook().ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "/webhooks/stripe", nil))
	if got := metricValue(t, counter) - before; got != 1 {
		t.Fatalf("bad signature count %v", got)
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
