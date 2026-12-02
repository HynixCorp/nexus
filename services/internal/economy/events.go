package economy

import (
	"context"
	"errors"
	"log/slog"
	"slices"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const (
	matchSubject  = "nexus.match.result"
	matchStream   = "NEXUS_MATCH_RESULTS"
	matchConsumer = "nexus-controlplane-economy"
)

// Publisher sends economy refresh notifications after their transactions commit.
type Publisher interface {
	Publish(context.Context, string, []byte) error
}

// CreditMatch credits the configured reward once per server and result ID.
func (s *Service) CreditMatch(ctx context.Context, event *v1.MatchResultEvent) error {
	result := event.GetResult()
	if result == nil || !idPattern.MatchString(event.GetServerId()) || !idPattern.MatchString(result.GameType) ||
		!keyPattern.MatchString(result.ResultId) || !event.At.IsValid() ||
		len(result.Participants) > 512 || len(result.Winners) > 512 {
		return errInvalid
	}
	now := s.now()
	at := event.At.AsTime()
	if at.After(now.Add(5*time.Minute)) || at.Before(now.AddDate(0, 0, -8)) {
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
	day := at.UTC().Format(time.DateOnly)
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

// RunMatchRewards consumes the shared match result stream through a separate
// durable consumer. A result is acknowledged only after the reward commit.
func (s *Service) RunMatchRewards(ctx context.Context, conn *nats.Conn, log *slog.Logger) error {
	js, err := jetstream.New(conn)
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		if err := s.consumeMatches(ctx, js, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "economy match consumer will retry", "error", err)
		}
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
	return nil
}

func (s *Service) consumeMatches(ctx context.Context, js jetstream.JetStream, log *slog.Logger) error {
	setup, cancel := context.WithTimeout(ctx, 5*time.Second)
	consumer, err := js.CreateOrUpdateConsumer(setup, matchStream, jetstream.ConsumerConfig{
		Durable: matchConsumer, FilterSubjects: []string{matchSubject, matchSubject + ".*"},
		AckPolicy: jetstream.AckExplicitPolicy, AckWait: time.Minute, MaxAckPending: 16,
	})
	cancel()
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		batch, err := consumer.Fetch(16, jetstream.FetchMaxWait(time.Second))
		if err != nil {
			return err
		}
		for msg := range batch.Messages() {
			s.handleMatch(ctx, msg, log)
		}
		if err := batch.Error(); err != nil && !errors.Is(err, nats.ErrTimeout) {
			return err
		}
	}
	return nil
}

func (s *Service) handleMatch(ctx context.Context, msg jetstream.Msg, log *slog.Logger) {
	result := new(v1.MatchResultEvent)
	err := proto.Unmarshal(msg.Data(), result)
	if err != nil || msg.Subject() != matchSubject && strings.TrimPrefix(msg.Subject(), matchSubject+".") != result.ServerId {
		err = errInvalid
	} else {
		attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
		err = s.CreditMatch(attempt, result)
		cancel()
	}
	switch {
	case err == nil:
		if err := msg.Ack(); err != nil {
			log.WarnContext(ctx, "economy match acknowledgement failed", "error", err)
		}
	case errors.Is(err, errInvalid):
		log.DebugContext(ctx, "economy discarded invalid match result")
		_ = msg.Term()
	default:
		log.WarnContext(ctx, "economy match reward will retry", "error", err)
		_ = msg.NakWithDelay(2 * time.Second)
	}
}

// RunMaintenance flushes the transactional outbox and updates due entitlements.
func (s *Service) RunMaintenance(ctx context.Context, bus Publisher, log *slog.Logger) error {
	ticker := time.NewTicker(500 * time.Millisecond)
	defer ticker.Stop()
	for ctx.Err() == nil {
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
