package agent

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const (
	heartbeatSubject = "nexus.server.heartbeat."
	matchSubject     = "nexus.match.result"
	serverBucket     = "nexus_servers"
)

var (
	errEventsUnavailable = errors.New("NATS events unavailable")
	errResultQueueFull   = errors.New("match result buffer is full")
)

type eventBus struct {
	conn *nats.Conn
	js   jetstream.JetStream
	log  *slog.Logger

	heartbeats chan struct{}
	matches    chan *pb.MatchResultEvent
	matchDone  chan struct{}
	mu         sync.Mutex
	closed     bool
}

func connectEvents(ctx context.Context, cfg Config, logger *slog.Logger) (*eventBus, error) {
	if cfg.Identity.NatsUrl == "" || cfg.Identity.ServerId == "" {
		return nil, nil
	}
	conn, err := nats.Connect(cfg.Identity.NatsUrl,
		nats.Name("nexus-agent/"+cfg.Identity.ServerId), nats.Timeout(2*time.Second),
		nats.RetryOnFailedConnect(true), nats.MaxReconnects(-1), nats.ReconnectBufSize(-1),
	)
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
		conn: conn, js: js, log: logger, heartbeats: make(chan struct{}, 1),
		matches: make(chan *pb.MatchResultEvent, 64), matchDone: make(chan struct{}),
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

func (b *eventBus) enqueue(event *pb.MatchResultEvent) error {
	if b == nil {
		return errEventsUnavailable
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errEventsUnavailable
	}
	select {
	case b.matches <- event:
		return nil
	default:
		return errResultQueueFull
	}
}

func (b *eventBus) serveMatches(ctx context.Context) {
	defer close(b.matchDone)
	for {
		select {
		case <-ctx.Done():
			return
		case event, ok := <-b.matches:
			if !ok {
				return
			}
			payload, err := proto.Marshal(event)
			if err != nil {
				b.log.Error("could not encode match result", "error", err)
				continue
			}
			if !b.retryMatch(ctx, payload) {
				return
			}
		}
	}
}

func (b *eventBus) retryMatch(ctx context.Context, payload []byte) bool {
	delay := 250 * time.Millisecond
	for ctx.Err() == nil {
		request, cancel := context.WithTimeout(ctx, 2*time.Second)
		err := b.conn.Publish(matchSubject, payload)
		if err == nil {
			err = b.conn.FlushWithContext(request)
		}
		cancel()
		if err == nil {
			return true
		}
		b.log.Debug("match result pending retry", "error", err)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
			delay = min(2*delay, 5*time.Second)
		}
	}
	return false
}

func (b *eventBus) finish(ctx context.Context) {
	if b == nil {
		return
	}
	b.mu.Lock()
	if !b.closed {
		b.closed = true
		close(b.matches)
	}
	b.mu.Unlock()
	select {
	case <-b.matchDone:
	case <-ctx.Done():
		b.log.Warn("timed out flushing buffered match results")
	}
}

func wake(ch chan<- struct{}) {
	select {
	case ch <- struct{}{}:
	default:
	}
}
