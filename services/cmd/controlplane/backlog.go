package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
)

var (
	consumerLag     = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "nexus_jetstream_consumer_pending", Help: "Undelivered plus unacknowledged messages per durable result consumer."}, []string{"stream", "consumer"})
	outboxDepth     = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "nexus_outbox_pending", Help: "Queued rows per outbox, capped at 1001; growth counts due rows."}, []string{"outbox"})
	backlogObserved = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "nexus_backlog_last_observed_timestamp_seconds", Help: "Last successful backlog collection by source."}, []string{"source"})
)

func sampleConsumers(ctx context.Context, js jetstream.JetStream) error {
	type consumer struct {
		stream, name string
		pending      float64
	}
	var consumers []consumer
	for _, name := range []string{"NEXUS_MATCH_RESULTS", matchresult.Stream, sessionresult.Stream} {
		stream, err := js.Stream(ctx, name)
		if err != nil {
			return err
		}
		list := stream.ListConsumers(ctx)
		for c := range list.Info() {
			if c.Config.Durable != "" {
				consumers = append(consumers, consumer{name, c.Config.Durable, float64(c.NumPending) + float64(c.NumAckPending)})
			}
		}
		if err := list.Err(); err != nil {
			return err
		}
	}
	consumerLag.Reset()
	for _, c := range consumers {
		consumerLag.WithLabelValues(c.stream, c.name).Set(c.pending)
	}
	return nil
}

func sampleOutboxes(ctx context.Context, pool *pgxpool.Pool) error {
	// Some extensions are optional. Discover only Nexus tables in the app search path.
	rows, err := pool.Query(ctx, `SELECT name FROM unnest($1::text[]) name WHERE to_regclass(name) IS NOT NULL`,
		[]string{"event_outbox", "social_outbox", "growth_outbox", "economy_outbox", "progression_outbox", "moderation_outbox"})
	if err != nil {
		return err
	}
	names, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	values := make(map[string]int)
	for _, name := range names {
		table := pgx.Identifier{name}.Sanitize()
		if name == "growth_outbox" {
			table += " WHERE due <= now()"
		}
		var pending int
		err := pool.QueryRow(ctx, "SELECT count(*) FROM (SELECT 1 FROM "+table+" LIMIT 1001) pending").Scan(&pending)
		if err != nil {
			return err
		}
		values[name] = pending
	}
	outboxDepth.Reset()
	for name, n := range values {
		outboxDepth.WithLabelValues(name).Set(float64(n))
	}
	return nil
}

func runBacklogMetrics(ctx context.Context, conn *nats.Conn, pool *pgxpool.Pool, log *slog.Logger) error {
	js, err := jetstream.New(conn)
	if err != nil {
		return fmt.Errorf("backlog metrics: %w", err)
	}
	defer consumerLag.Reset()
	defer outboxDepth.Reset()
	defer backlogObserved.Reset()
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	sample := func(source string, read func(context.Context) error) {
		stamp := backlogObserved.WithLabelValues(source)
		attempt, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		if err := read(attempt); err != nil {
			if !errors.Is(err, context.Canceled) {
				log.Warn("backlog sampling failed", "source", source, "error", err)
			}
			return
		}
		stamp.SetToCurrentTime()
	}
	for ctx.Err() == nil {
		sample("jetstream", func(c context.Context) error { return sampleConsumers(c, js) })
		if pool != nil {
			sample("postgres", func(c context.Context) error { return sampleOutboxes(c, pool) })
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	return nil
}
