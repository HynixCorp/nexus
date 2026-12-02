package social

import (
	"context"
	"crypto/ed25519"
	"errors"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/nats-io/nats.go"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
)

const (
	// GuildTagsSubject carries public display invalidations, separate from private social messages.
	GuildTagsSubject = "nexus.social.guild-tags"
	matchConsumer    = "nexus-social-guild-xp"
)

// Run publishes the outbox, observes the KV-backed player directory and
// processes the durable match-result subscription while this replica leads.
func (s *Service) Run(ctx context.Context, publisher Publisher, conn *nats.Conn, key ed25519.PublicKey) error {
	group, ctx := errgroup.WithContext(ctx)
	group.Go(func() error { return s.runOutbox(ctx, publisher) })
	group.Go(func() error { return s.runPresence(ctx) })
	group.Go(func() error {
		return matchresult.Run(ctx, conn, key, matchConsumer, func(ctx context.Context, event *v1.MatchResultEvent) error {
			err := s.applyMatch(ctx, event)
			if errors.Is(err, errInvalidMatch) {
				return matchresult.ErrInvalid
			}
			return err
		}, s.log)
	})
	return group.Wait()
}

func (s *Service) runOutbox(ctx context.Context, publisher Publisher) error {
	retry := time.NewTicker(time.Second)
	defer retry.Stop()
	prune := time.NewTicker(time.Minute)
	defer prune.Stop()
	for ctx.Err() == nil {
		for range 128 {
			request, cancel := context.WithTimeout(ctx, 4*time.Second)
			delivered, err := s.store.deliver(request, s.now(), func(payload []byte) error {
				return publishSocialEvent(request, publisher, payload)
			})
			cancel()
			if err != nil && ctx.Err() == nil {
				s.log.WarnContext(ctx, "social event will retry", "error", err)
			}
			if err != nil || !delivered {
				break
			}
		}
		select {
		case <-ctx.Done():
		case <-s.wake:
		case <-retry.C:
		case <-prune.C:
			request, cancel := context.WithTimeout(ctx, 5*time.Second)
			if err := s.store.prune(request, s.now()); err != nil && ctx.Err() == nil {
				s.log.WarnContext(ctx, "social data pruning will retry", "error", err)
			}
			cancel()
		}
	}
	return nil
}

func publishSocialEvent(ctx context.Context, publisher Publisher, payload []byte) error {
	var event v1.SocialEvent
	if err := proto.Unmarshal(payload, &event); err != nil {
		return err
	}
	if affected := guildTagChanges(&event); len(affected) > 0 {
		invalidation, err := proto.Marshal(&v1.SocialEvent{
			Kind: event.Kind, RecipientUuids: affected,
		})
		if err != nil {
			return err
		}
		if err := publisher.Publish(ctx, GuildTagsSubject, invalidation); err != nil {
			return err
		}
	}
	return publisher.Publish(ctx, eventSubject, payload)
}

func guildTagChanges(event *v1.SocialEvent) []string {
	if event.Kind != v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED {
		return nil
	}
	switch event.Text {
	case "disband":
		return event.RecipientUuids
	case "create", "join", "leave", "kick":
		if player := event.Actor.GetUuid(); player != "" {
			return []string{player}
		}
	}
	return nil
}

func (s *Service) runPresence(ctx context.Context) error {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	var previous map[string]*v1.PlayerLocation
	missingSince := map[string]time.Time{}
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-tick.C:
			current, ready := s.deps.Directory.Locations()
			if !ready {
				previous = nil
				clear(missingSince)
				continue
			}
			if previous != nil {
				s.reconcilePresence(ctx, previous, current, missingSince)
			}
			previous = current
		}
	}
}

func (s *Service) reconcilePresence(ctx context.Context, previous, current map[string]*v1.PlayerLocation, missingSince map[string]time.Time) {
	now := s.now()
	call := func(action func(context.Context) error) {
		request, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		if err := action(request); err != nil && ctx.Err() == nil {
			s.log.WarnContext(ctx, "social presence transition failed", "error", err)
		}
	}
	for id, location := range current {
		old := previous[id]
		delete(missingSince, id)
		if old == nil {
			call(func(ctx context.Context) error { return s.notifyPresence(ctx, location.Player, true) })
		}
		if old != nil && old.ServerId != "" && old.ServerId != location.ServerId && location.ServerId != "" {
			call(func(ctx context.Context) error { return s.FollowLeader(ctx, location.Player) })
		}
	}
	for id, old := range previous {
		if current[id] != nil {
			continue
		}
		since, found := missingSince[id]
		if !found {
			missingSince[id] = now
			since = now
		}
		// A player may switch proxies between KV snapshots.
		if now.Sub(since) < 3*time.Second {
			current[id] = old
			continue
		}
		delete(missingSince, id)
		call(func(ctx context.Context) error { return s.notifyPresence(ctx, old.Player, false) })
	}
}
