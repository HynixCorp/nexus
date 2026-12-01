package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"net/url"
	"time"

	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/internal/platform/workload"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const (
	heartbeatSubject = "nexus.server.heartbeat."
	matchSubject     = "nexus.match.result"
	serverBucket     = "nexus_servers"
	matchAckTimeout  = 2 * time.Second
)

var errEventsUnavailable = errors.New("NATS events unavailable")

type eventBus struct {
	conn *nats.Conn
	js   jetstream.JetStream
	log  *slog.Logger

	heartbeats chan struct{}
	// ackWait bounds one wait for a JetStream publish acknowledgment.
	ackWait time.Duration
}

func connectEvents(ctx context.Context, cfg Config, logger *slog.Logger) (*eventBus, error) {
	if cfg.Identity.NatsUrl == "" || cfg.Identity.ServerId == "" {
		return nil, nil
	}
	options := []nats.Option{
		nats.Name("nexus-agent/" + cfg.Identity.ServerId), nats.Timeout(2 * time.Second),
		nats.RetryOnFailedConnect(true), nats.MaxReconnects(-1), nats.ReconnectBufSize(-1),
		// A per-server login is authorized by the control plane. While that is
		// unavailable the broker rejects the login, which must not end retries.
		nats.IgnoreAuthErrorAbort(),
		nats.ErrorHandler(func(_ *nats.Conn, _ *nats.Subscription, err error) {
			logger.Debug("NATS connection error", "error", err)
		}),
	}
	// A per-server login may only receive replies under its own inbox prefix.
	if endpoint, err := url.Parse(cfg.Identity.NatsUrl); err == nil && endpoint.User.Username() == workload.NATSUser(cfg.Identity.ServerId) {
		options = append(options, nats.CustomInboxPrefix(workload.NATSInboxPrefix(cfg.Identity.ServerId)))
	}
	conn, err := nats.Connect(cfg.Identity.NatsUrl, options...)
	if err != nil {
		return nil, fmt.Errorf("could not initialize NATS connection")
	}
	if ctx.Err() != nil {
		conn.Close()
		return nil, ctx.Err()
	}
	js, err := jetstream.New(conn)
	if err != nil {
		conn.Close()
		return nil, err
	}
	return &eventBus{
		conn: conn, js: js, log: logger, heartbeats: make(chan struct{}, 1), ackWait: matchAckTimeout,
	}, nil
}

func (b *eventBus) heartbeat() {
	if b != nil {
		wake(b.heartbeats)
	}
}

func (b *eventBus) serveHeartbeats(ctx context.Context, latest func() *pb.ServerHeartbeatEvent) {
	var kv jetstream.KeyValue
	for {
		select {
		case <-ctx.Done():
			return
		case <-b.heartbeats:
			event := latest()
			if event == nil || !b.conn.IsConnected() {
				continue
			}
			raw, err := proto.Marshal(event)
			if err != nil {
				b.log.Warn("invalid heartbeat", "error", err)
				continue
			}
			if err := b.conn.Publish(heartbeatSubject+event.ServerId, raw); err != nil {
				b.log.Debug("heartbeat publish failed", "error", err)
			}
			request, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
			if kv == nil {
				kv, err = b.js.KeyValue(request, serverBucket)
			}
			if kv != nil {
				_, err = kv.Put(request, event.ServerId, raw)
			}
			cancel()
			if err != nil {
				kv = nil
				if !errors.Is(err, jetstream.ErrBucketNotFound) {
					b.log.Debug("server KV update failed", "error", err)
				}
			}
		}
	}
}

// publishMatch stores one match result in JetStream and returns only after the
// stream acknowledged it. A stable result ID becomes the JetStream message ID,
// so a retried report within the stream's duplicate window is stored once.
func (b *eventBus) publishMatch(ctx context.Context, event *pb.MatchResultEvent) error {
	if b == nil || b.conn == nil || !b.conn.IsConnected() {
		return errEventsUnavailable
	}
	payload, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	// The plugin outbox owns retries; a missing stream is reported at once.
	options := []jetstream.PublishOpt{jetstream.WithRetryAttempts(0)}
	if id := event.GetResult().GetResultId(); id != "" {
		sum := sha256.Sum256([]byte(event.ServerId + "\x00" + id))
		options = append(options, jetstream.WithMsgID(hex.EncodeToString(sum[:])))
	}
	publish := func(subject string) error {
		request, cancel := context.WithTimeout(ctx, b.ackWait)
		defer cancel()
		_, err := b.js.Publish(request, subject, payload, options...)
		return err
	}
	err = publish(matchSubject + "." + event.ServerId)
	if errors.Is(err, jetstream.ErrNoStreamResponse) {
		// A control plane from before server-scoped results captures only the
		// role-wide subject. Per-server broker credentials reject this publish.
		err = publish(matchSubject)
	}
	return err
}

func wake(ch chan<- struct{}) {
	select {
	case ch <- struct{}{}:
	default:
	}
}
