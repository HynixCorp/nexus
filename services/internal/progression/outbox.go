package progression

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const rewardSubject = "reward"

type rewardGrant struct {
	Player, Key, Reason string
	Reward              Reward
}

func queueReward(tx transaction, id, key, reason string, reward Reward, at time.Time) (bool, error) {
	_, exists, err := load[receipt](tx, "receipt", id, key)
	if err != nil || exists {
		return false, err
	}
	if err := save(tx, "receipt", id, key, receipt{Reward: reward}); err != nil {
		return false, err
	}
	if reward.Coins == 0 && reward.Gems == 0 && len(reward.Items) == 0 {
		return true, nil
	}
	payload, err := json.Marshal(rewardGrant{id, key, reason, reward})
	if err != nil {
		return false, err
	}
	return true, tx.enqueue(delivery{stableID("reward", id, key), rewardSubject, payload}, at)
}

func emit(tx transaction, event *v1.ProgressionEvent, kind string, at time.Time, source string) error {
	event.Id = stableID("event", event.PlayerUuid, kind, source)
	event.At = timestamppb.New(at)
	payload, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	return tx.enqueue(delivery{event.Id, "nexus.progression." + kind, payload}, at)
}

// Publisher sends protobuf notifications with their NATS subjects.
type Publisher interface {
	Publish(context.Context, string, []byte) error
}

// RunOutbox delivers rewards and events until canceled. Economy deduplicates
// retried grants. Toast readers can deduplicate notifications by event ID.
func (s *Service) RunOutbox(ctx context.Context, publisher Publisher, log *slog.Logger) error {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := s.flush(ctx, publisher, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "progression outbox will retry", "error", err)
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	return nil
}

func (s *Service) flush(ctx context.Context, publisher Publisher, log *slog.Logger) error {
	now := s.now()
	items, err := s.store.pending(ctx, now, 64)
	if err != nil {
		return err
	}
	for _, d := range items {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		attempt, cancel := context.WithTimeout(ctx, 3*time.Second)
		err := s.deliver(attempt, publisher, d)
		cancel()
		var retry time.Time
		if err != nil {
			log.WarnContext(ctx, "progression delivery will retry", "id", d.ID, "subject", d.Subject, "error", err)
			retry = now.Add(time.Minute)
		}
		if err := s.store.finish(ctx, d.ID, retry); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) deliver(ctx context.Context, publisher Publisher, d delivery) error {
	if d.Subject != rewardSubject {
		return publisher.Publish(ctx, d.Subject, d.Payload)
	}
	if s.economy == nil {
		return errors.New("economy is disabled")
	}
	var grant rewardGrant
	if err := json.Unmarshal(d.Payload, &grant); err != nil {
		return err
	}
	return s.economy.GrantProgressionReward(ctx, grant.Player, grant.Key, grant.Reason, grant.Reward)
}
