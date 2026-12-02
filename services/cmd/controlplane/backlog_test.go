package main

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func TestConsumerBacklogMetrics(t *testing.T) {
	broker, err := server.NewServer(&server.Options{Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true})
	require(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	if !broker.ReadyForConnections(time.Second * 10) {
		t.Fatal("broker startup failed")
	}
	conn, err := nats.Connect(broker.ClientURL())
	require(t, err)
	defer conn.Close()
	js, err := jetstream.New(conn)
	require(t, err)
	for _, name := range []string{"NEXUS_MATCH_RESULTS", matchresult.Stream, sessionresult.Stream} {
		stream, err := js.CreateStream(t.Context(), jetstream.StreamConfig{Name: name, Subjects: []string{name}})
		require(t, err)
		_, err = stream.CreateConsumer(t.Context(), jetstream.ConsumerConfig{Durable: "drill", AckPolicy: jetstream.AckExplicitPolicy})
		require(t, err)
		_, err = js.Publish(t.Context(), name, []byte("pending"))
		require(t, err)
	}
	require(t, sampleConsumers(t.Context(), js))
	if n := metricValue(t, consumerLag.WithLabelValues(sessionresult.Stream, "drill")); n != 1 {
		t.Fatalf("lag = %v", n)
	}
}
func TestOutboxBacklogMetrics(t *testing.T) {
	raw := os.Getenv("NEXUS_TEST_POSTGRES_URL")
	if raw == "" {
		t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
	}
	cfg, err := pgxpool.ParseConfig(raw)
	require(t, err)
	// All fixture tables are session-local. Pin sampling to that connection.
	cfg.MaxConns = 1
	cfg.ConnConfig.RuntimeParams["search_path"] = "pg_temp"
	pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
	require(t, err)
	defer pool.Close()
	_, err = pool.Exec(t.Context(), `CREATE TEMP TABLE growth_outbox(due timestamptz); INSERT INTO growth_outbox VALUES (now()),(now()+interval '1 day');
 CREATE TEMP TABLE event_outbox(id int); INSERT INTO event_outbox SELECT generate_series(1,2000)`)
	require(t, err)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	require(t, sampleOutboxes(ctx, pool))
	for name, want := range map[string]float64{"growth_outbox": 1, "event_outbox": 1001} {
		if n := metricValue(t, outboxDepth.WithLabelValues(name)); n != want {
			t.Fatalf("%s = %v", name, n)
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
