// Package matchresult defines the control-plane match intake and verified stream.
package matchresult

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"log/slog"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const (
	// Procedure receives a MatchResultEvent using the Connect unary protocol.
	Procedure = "/nexus.internal.MatchResults/Report"
	// Stream contains only results admitted by the control plane.
	Stream = "NEXUS_VERIFIED_MATCH_RESULTS"
	// Prefix is reserved for the control plane by the broker ACLs.
	Prefix = "nexus.match.verified."
	// Subjects is the filter used by each independent durable consumer.
	Subjects = Prefix + "*"
	// MaxAge is the maximum time from match completion to verification.
	MaxAge = 2 * time.Minute
	// MaxDuration bounds replay of proxy presence history and match intervals.
	MaxDuration = 6 * time.Hour
	// MinDuration and MinParticipants are the network-wide qualification floors.
	MinDuration     = 15 * time.Second
	MinParticipants = 2
	signatureHeader = "Nexus-Match-Signature"
)

// ErrInvalid marks an event that can never be applied.
var ErrInvalid = errors.New("invalid verified match result")

// Publish authenticates the exact payload bytes and waits for JetStream's PubAck.
func Publish(ctx context.Context, js jetstream.JetStream, key ed25519.PrivateKey, event *v1.MatchResultEvent) error {
	if len(key) != ed25519.PrivateKeySize {
		return errors.New("match signing key unavailable")
	}
	payload, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	msg := nats.NewMsg(Prefix + event.ServerId)
	msg.Data = payload
	msg.Header.Set(signatureHeader, base64.RawStdEncoding.EncodeToString(ed25519.Sign(key, signedPayload(payload))))
	sum := sha256.Sum256([]byte(event.ServerId + "\x00" + event.GetResult().GetResultId()))
	request, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	_, err = js.PublishMsg(request, msg, jetstream.WithRetryAttempts(0), jetstream.WithMsgID(hex.EncodeToString(sum[:])))
	return err
}

func signedPayload(payload []byte) []byte {
	return append([]byte("nexus-verified-match-v1\x00"), payload...)
}

// Decode validates the signature, subject, and eligibility of legacy arena results.
func Decode(key ed25519.PublicKey, msg jetstream.Msg) (*v1.MatchResultEvent, error) {
	event, err := decodeSigned(key, msg)
	if err == nil && strings.HasPrefix(event.ServerId, "cup-") {
		result := event.GetResult()
		if result.GetDurationSeconds() < int64(MinDuration/time.Second) || len(result.GetParticipants()) < MinParticipants {
			return nil, ErrInvalid
		}
	}
	return event, err
}

func decodeSigned(key ed25519.PublicKey, msg jetstream.Msg) (*v1.MatchResultEvent, error) {
	signature, err := base64.RawStdEncoding.DecodeString(msg.Headers().Get(signatureHeader))
	if err != nil || len(key) != ed25519.PublicKeySize || !ed25519.Verify(key, signedPayload(msg.Data()), signature) {
		return nil, ErrInvalid
	}
	event := new(v1.MatchResultEvent)
	if err := proto.Unmarshal(msg.Data(), event); err != nil || msg.Subject() != Prefix+event.ServerId {
		return nil, ErrInvalid
	}
	return event, nil
}

// Run delivers verified matches to an independent durable consumer until canceled.
func Run(ctx context.Context, conn *nats.Conn, key ed25519.PublicKey, durable string,
	apply func(context.Context, *v1.MatchResultEvent) error, log *slog.Logger,
) error {
	return RunVerified(ctx, conn, Stream, Subjects, durable,
		func(msg jetstream.Msg) (*v1.MatchResultEvent, error) { return Decode(key, msg) }, apply, log)
}

// RunTournamentConsumer also delivers legacy short arena results so an
// in-progress bracket can settle results signed before the intake split.
func RunTournamentConsumer(ctx context.Context, conn *nats.Conn, key ed25519.PublicKey, durable string,
	apply func(context.Context, *v1.MatchResultEvent) error, log *slog.Logger,
) error {
	return RunVerified(ctx, conn, Stream, Subjects, durable,
		func(msg jetstream.Msg) (*v1.MatchResultEvent, error) { return decodeSigned(key, msg) }, apply, log)
}

// RunVerified delivers authenticated results from one stream to a durable
// consumer. A decoder or consumer returning ErrInvalid ends redelivery.
func RunVerified[T any](ctx context.Context, conn *nats.Conn, stream, subjects, durable string,
	decode func(jetstream.Msg) (T, error), apply func(context.Context, T) error, log *slog.Logger,
) error {
	js, err := jetstream.New(conn)
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		if err := consume(ctx, js, stream, subjects, durable, decode, apply, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "result consumer will retry", "consumer", durable, "error", err)
		}
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
	return nil
}

func consume[T any](ctx context.Context, js jetstream.JetStream, stream, subjects, durable string,
	decode func(jetstream.Msg) (T, error), apply func(context.Context, T) error, log *slog.Logger,
) error {
	setup, cancel := context.WithTimeout(ctx, 5*time.Second)
	consumer, err := js.CreateOrUpdateConsumer(setup, stream, jetstream.ConsumerConfig{
		Durable: durable, FilterSubject: subjects, AckPolicy: jetstream.AckExplicitPolicy,
		AckWait: 45 * time.Second, MaxAckPending: 1,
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
		case msg, ok := <-batch.Messages():
			if !ok {
				if err := batch.Error(); err != nil {
					return err
				}
				continue
			}
			event, err := decode(msg)
			if err == nil {
				attempt, cancel := context.WithTimeout(ctx, 30*time.Second)
				err = apply(attempt, event)
				cancel()
			}
			switch {
			case errors.Is(err, ErrInvalid):
				_ = msg.Term()
			case err != nil:
				log.WarnContext(ctx, "verified result will retry", "consumer", durable, "error", err)
				_ = msg.NakWithDelay(2 * time.Second)
			default:
				if err := msg.Ack(); err != nil {
					log.WarnContext(ctx, "verified result acknowledgement failed", "consumer", durable, "error", err)
				}
			}
		}
	}
	return nil
}
