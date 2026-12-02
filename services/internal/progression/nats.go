package progression

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const matchSubject = "nexus.match.result"

// MatchEligibility checks whether the publishing server is an official game.
type MatchEligibility func(context.Context, *v1.MatchResultEvent) (bool, error)

// RunMatches consumes match results through a durable, independent consumer.
// The existing PlayerService retains its own results and aggregates.
func (s *Service) RunMatches(ctx context.Context, conn *nats.Conn, eligible MatchEligibility, log *slog.Logger) error {
	js, err := jetstream.New(conn)
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		if err := s.consumeMatches(ctx, js, eligible, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "progression match consumer will retry", "error", err)
		}
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
	return nil
}

func (s *Service) consumeMatches(ctx context.Context, js jetstream.JetStream, eligible MatchEligibility, log *slog.Logger) error {
	setup, cancel := context.WithTimeout(ctx, 5*time.Second)
	name, err := js.StreamNameBySubject(setup, matchSubject)
	if err != nil {
		cancel()
		return err
	}
	consumer, err := js.CreateOrUpdateConsumer(setup, name, jetstream.ConsumerConfig{
		Durable: "nexus-controlplane-progression", FilterSubjects: []string{matchSubject, matchSubject + ".*"},
		AckPolicy: jetstream.AckExplicitPolicy, AckWait: 45 * time.Second, MaxAckPending: 1,
	})
	cancel()
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		batch, err := consumer.Fetch(1, jetstream.FetchMaxWait(time.Second))
		if err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return nil
		case msg, open := <-batch.Messages():
			if !open {
				if err := batch.Error(); err != nil {
					return err
				}
				continue
			}
			s.handleMatch(ctx, msg, eligible, log)
		}
	}
	return nil
}

func (s *Service) handleMatch(ctx context.Context, msg jetstream.Msg, eligible MatchEligibility, log *slog.Logger) {
	event := new(v1.MatchResultEvent)
	err := proto.Unmarshal(msg.Data(), event)
	if err != nil || (msg.Subject() != matchSubject && strings.TrimPrefix(msg.Subject(), matchSubject+".") != event.ServerId) ||
		!labelPattern.MatchString(event.ServerId) || !event.At.IsValid() || event.At.AsTime().After(s.now().Add(5*time.Minute)) {
		err = errInvalidMatch
	} else {
		attempt, cancel := context.WithTimeout(ctx, 30*time.Second)
		var official bool
		official, err = eligible(attempt, event)
		if err == nil {
			err = s.Ingest(attempt, event, official)
		}
		cancel()
	}
	switch {
	case err == nil:
		if err := msg.Ack(); err != nil {
			log.WarnContext(ctx, "progression match acknowledgement failed", "error", err)
		}
	case errors.Is(err, errInvalidMatch):
		log.WarnContext(ctx, "discarding invalid progression match result")
		_ = msg.Term()
	default:
		log.WarnContext(ctx, "progression match will retry", "error", err)
		_ = msg.NakWithDelay(2 * time.Second)
	}
}
