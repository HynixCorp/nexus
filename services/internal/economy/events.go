package economy

import (
	"context"
	"log/slog"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

const (
	matchRewardMaxAge   = 8 * 24 * time.Hour
	matchClaimRetention = matchRewardMaxAge + 24*time.Hour
)

// Publisher sends economy refresh notifications after their transactions commit.
type Publisher interface {
	Publish(context.Context, string, []byte) error
}

// CreditMatch credits a verified official result once per server and result ID.
func (s *Service) CreditMatch(ctx context.Context, event *v1.MatchResultEvent) error {
	result := event.GetResult()
	if result == nil || !idPattern.MatchString(event.GetServerId()) || !idPattern.MatchString(result.GameType) ||
		!keyPattern.MatchString(result.ResultId) || !event.At.IsValid() ||
		len(result.Participants) > 512 || len(result.Winners) > 512 {
		return errInvalid
	}
	now := s.now()
	at := event.At.AsTime()
	if at.After(now.Add(5*time.Minute)) || at.Before(now.Add(-matchRewardMaxAge)) {
		return errInvalid
	}
	reward, configured := s.config.MatchRewards[result.GameType]
	if !configured || result.DurationSeconds < reward.MinimumSeconds || reward.Participation+reward.Win == 0 {
		return nil
	}
	players := make(map[string]bool, len(result.Participants))
	ids := make([]string, 0, len(result.Participants))
	for _, p := range result.Participants {
		id := normalizeUUID(p.GetUuid())
		if id == "" {
			return errInvalid
		}
		if _, found := players[id]; !found {
			ids = append(ids, id)
		}
		players[id] = false
	}
	for _, p := range result.Winners {
		id := normalizeUUID(p.GetUuid())
		if _, found := players[id]; found {
			players[id] = true
		}
	}
	if len(ids) == 0 {
		return nil
	}
	slices.Sort(ids)
	key := event.ServerId + ":" + result.ResultId
	day := now.UTC().Format(time.DateOnly)
	return s.store.transact(ctx, ids, func(tx transaction) error {
		first, err := tx.claimMatch(key, at)
		if err != nil || !first {
			return err
		}
		for _, player := range ids {
			earned, err := tx.earned(player, day, 0)
			if err != nil {
				return err
			}
			amount := reward.Participation
			if players[player] {
				amount += reward.Win
			}
			amount = min(s.config.DailyCoinCap-earned, amount)
			if amount <= 0 {
				continue
			}
			if _, err := tx.earned(player, day, amount); err != nil {
				return err
			}
			if err := s.changeBalance(tx, journalEntry{
				Player: player, Key: "match:" + key, Actor: "match:" + event.ServerId,
				Reason: "Completed " + result.GameType + " match", Coins: amount, At: at,
			}); err != nil {
				return err
			}
		}
		return nil
	})
}

// RunMaintenance flushes the transactional outbox, updates due entitlements and
// prunes old match claims. The control-plane leader runs this worker.
func (s *Service) RunMaintenance(ctx context.Context, bus Publisher, log *slog.Logger) error {
	ticker := time.NewTicker(500 * time.Millisecond)
	defer ticker.Stop()
	var nextPrune time.Time
	for ctx.Err() == nil {
		now := s.now()
		if !now.Before(nextPrune) {
			nextPrune = now.Add(time.Hour)
			attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
			err := s.pruneMatchClaims(attempt, now)
			cancel()
			if err != nil && ctx.Err() == nil {
				log.WarnContext(ctx, "economy match claim pruning will retry", "error", err)
				nextPrune = now.Add(time.Minute)
			}
		}
		attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
		if err := s.runDue(attempt); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "economy entitlement update will retry", "error", err)
		}
		cancel()
		attempt, cancel = context.WithTimeout(ctx, 10*time.Second)
		if err := s.flushEvents(attempt, bus); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "economy notifications will retry", "error", err)
		}
		cancel()
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	return nil
}

func (s *Service) pruneMatchClaims(ctx context.Context, now time.Time) error {
	return s.store.pruneMatchClaims(ctx, now.Add(-matchClaimRetention))
}

func (s *Service) runDue(ctx context.Context) error {
	now := s.now()
	due, err := s.store.expired(ctx, now)
	if err != nil {
		return err
	}
	for _, player := range due {
		if err := s.store.transact(ctx, []string{player}, func(tx transaction) error {
			if err := s.grantLifetimeStipend(tx, player, now); err != nil {
				return err
			}
			return s.changeEntitlements(tx, player, now)
		}); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) flushEvents(ctx context.Context, bus Publisher) error {
	batch, err := s.store.events(ctx)
	if err != nil {
		return err
	}
	for _, e := range batch {
		payload, err := proto.Marshal(&v1.EconomyPlayerChangedEvent{PlayerUuid: e.Player})
		if err != nil {
			return err
		}
		if err := bus.Publish(ctx, e.Subject, payload); err != nil {
			return err
		}
		if err := s.store.ack(ctx, e.ID); err != nil {
			return err
		}
	}
	return nil
}
