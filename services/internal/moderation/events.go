package moderation

import (
	"context"
	"log/slog"
	"time"
)

// Publisher sends binary Nexus messages. The control-plane NATSBus implements it.
type Publisher interface {
	Publish(context.Context, string, []byte) error
}

// RunEvents delivers committed events, retrying when NATS is unavailable, and prunes
// aged IP sightings. It returns after the parent context is canceled.
func RunEvents(ctx context.Context, store Store, publisher Publisher, log *slog.Logger) error {
	if log == nil {
		log = slog.Default()
	}
	tick := time.NewTicker(500 * time.Millisecond)
	defer tick.Stop()
	nextPrune, nextWarning := time.Time{}, time.Time{}
	for ctx.Err() == nil {
		now := time.Now()
		if !now.Before(nextPrune) {
			pruneCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
			if err := store.PruneIP(pruneCtx, now.Add(-observationAge)); err != nil {
				log.WarnContext(ctx, "could not prune moderation IP sightings")
			}
			cancel()
			nextPrune = now.Add(time.Hour)
		}
		for range 64 {
			deliveryCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
			delivered, err := store.Deliver(deliveryCtx, func(event Event) error {
				return publisher.Publish(deliveryCtx, event.Subject, event.Data)
			})
			cancel()
			if err != nil && ctx.Err() == nil && !now.Before(nextWarning) {
				log.WarnContext(ctx, "moderation event delivery failed; will retry")
				nextWarning = now.Add(30 * time.Second)
			}
			if !delivered || err != nil {
				break
			}
		}
		select {
		case <-ctx.Done():
		case <-tick.C:
		}
	}
	return nil
}
