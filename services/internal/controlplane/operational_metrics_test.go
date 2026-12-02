package controlplane

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func TestAssignmentWaitMetrics(t *testing.T) {
	template, fleet := skywars()
	s, _ := testService(t, template, fleet)
	now := time.Now()
	s.now = func() time.Time { return now }
	ctx := lobby(t)
	_, err := s.Enqueue(ctx, connect.NewRequest(&v1.EnqueueRequest{GameType: "skywars", Players: []*v1.PlayerRef{{Uuid: ownerID}}}))
	must(t, err)
	now = now.Add(35 * time.Second)
	must(t, s.assignTickets(ctx, nil))
	if n := metricValue(t, oldestWait); n != 35 {
		t.Fatalf("oldest = %v", n)
	}
	read := func() *dto.Histogram { m := new(dto.Metric); must(t, assignmentWait.Write(m)); return m.Histogram }
	before := read()
	live := []LiveServer{heartbeat("game", fleet.Name, "", true, waiting, 0, 1)}
	must(t, s.assignTickets(ctx, live))
	now = now.Add(time.Second)
	must(t, s.assignTickets(ctx, live))
	after := read()
	if after.GetSampleCount()-before.GetSampleCount() != 1 || after.GetSampleSum()-before.GetSampleSum() != 35 {
		t.Fatalf("before %v, after %v", before, after)
	}
}
func TestDomainProofMetrics(t *testing.T) {
	s, _ := testService(t)
	s.resolve = &slowDNS{}
	counter := domainProofFailures.WithLabelValues("claim")
	before := metricValue(t, counter)
	candidate := record[hostnameRecord]{id: "pending.example.net", value: hostnameRecord{Token: "expected", LeaseUntil: time.Now().Add(time.Hour)}}
	must(t, s.verifyDomain(t.Context(), candidate))
	if n := metricValue(t, counter) - before; n != 1 {
		t.Fatalf("failed proof = %v", n)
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
