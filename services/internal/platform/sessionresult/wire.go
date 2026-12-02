// Package sessionresult defines the session result relay and signed stream.
package sessionresult

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"log/slog"
	"regexp"
	"strconv"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/google/uuid"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const (
	// Procedure receives a SessionResultReport using the Connect unary protocol.
	Procedure = "/nexus.internal.SessionResults/Report"
	// Stream retains only results admitted by the control plane.
	Stream = "NEXUS_VERIFIED_SESSION_RESULTS"
	// Prefix is reserved for the control plane by the broker ACLs.
	Prefix = "nexus.session.verified."
	// Subjects is the filter for independent session consumers.
	Subjects = Prefix + "*"
	// Window is one completed UTC minute.
	Window = time.Minute
	// MinPresence is the minimum continuous proxy presence in that minute.
	MinPresence = 15 * time.Second
	// MaxEventAge allows a day of headroom beyond the verified stream's retention.
	MaxEventAge = 8 * 24 * time.Hour
	// MaxPlayers bounds result size below the broker's default payload ceiling.
	MaxPlayers      = 256
	signatureHeader = "Nexus-Session-Signature"
)

var label = regexp.MustCompile(`^[a-z0-9][a-z0-9_.-]{0,63}$`)

// ID identifies a verified server report for the lifetime of its consumers.
func ID(event *v1.VerifiedSessionResult) string {
	return event.GetServerId() + ":" + strconv.FormatInt(event.GetWindowStart().GetSeconds(), 10)
}

// Recent checks a completed window against the consumer's replay horizon.
func Recent(completed, now time.Time) bool {
	return !completed.Before(now.Add(-MaxEventAge)) && !completed.After(now.Add(5*time.Minute))
}

// Validate checks the routing identity, window and qualified players.
func Validate(event *v1.VerifiedSessionResult) bool {
	start := event.GetWindowStart()
	if !label.MatchString(event.GetServerId()) || !label.MatchString(event.GetGameType()) ||
		!label.MatchString(event.GetMode()) || !start.IsValid() ||
		start.GetSeconds()%int64(Window/time.Second) != 0 || start.GetNanos() != 0 ||
		len(event.GetPlayers()) == 0 || len(event.GetPlayers()) > MaxPlayers {
		return false
	}
	for raw, player := range event.GetPlayers() {
		id, err := uuid.Parse(raw)
		if err != nil || id == uuid.Nil || id.String() != raw ||
			player.GetPresentSeconds() < int64(MinPresence/time.Second) ||
			player.GetPresentSeconds() > int64(Window/time.Second) || len(player.GetStats().GetDeltas()) == 0 {
			return false
		}
	}
	return true
}

// Publish signs a frozen outbox payload and waits for the broker to persist it.
func Publish(ctx context.Context, js jetstream.JetStream, key ed25519.PrivateKey, subject string, payload []byte) error {
	if len(key) != ed25519.PrivateKeySize {
		return errors.New("session signing key unavailable")
	}
	event := new(v1.VerifiedSessionResult)
	if err := proto.Unmarshal(payload, event); err != nil || subject != Prefix+event.GetServerId() || !Validate(event) {
		return matchresult.ErrInvalid
	}
	msg := nats.NewMsg(subject)
	msg.Data = payload
	msg.Header.Set(signatureHeader, base64.RawStdEncoding.EncodeToString(ed25519.Sign(key, signedPayload(payload))))
	sum := sha256.Sum256([]byte(ID(event)))
	attempt, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	_, err := js.PublishMsg(attempt, msg, jetstream.WithRetryAttempts(0), jetstream.WithMsgID(hex.EncodeToString(sum[:])))
	return err
}

func signedPayload(payload []byte) []byte {
	return append([]byte("nexus-verified-session-v1\x00"), payload...)
}

// Decode verifies the control-plane signature and the server-scoped subject.
func Decode(key ed25519.PublicKey, msg jetstream.Msg) (*v1.VerifiedSessionResult, error) {
	signature, err := base64.RawStdEncoding.DecodeString(msg.Headers().Get(signatureHeader))
	if err != nil || len(key) != ed25519.PublicKeySize || !ed25519.Verify(key, signedPayload(msg.Data()), signature) {
		return nil, matchresult.ErrInvalid
	}
	event := new(v1.VerifiedSessionResult)
	if err := proto.Unmarshal(msg.Data(), event); err != nil || msg.Subject() != Prefix+event.GetServerId() || !Validate(event) {
		return nil, matchresult.ErrInvalid
	}
	return event, nil
}

// Run delivers verified sessions to one independent durable consumer.
func Run(ctx context.Context, conn *nats.Conn, key ed25519.PublicKey, durable string,
	apply func(context.Context, *v1.VerifiedSessionResult) error, log *slog.Logger,
) error {
	return matchresult.RunVerified(ctx, conn, Stream, Subjects, durable,
		func(msg jetstream.Msg) (*v1.VerifiedSessionResult, error) { return Decode(key, msg) }, apply, log)
}
