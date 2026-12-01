package controlplane

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
)

const (
	serverBucket  = "nexus_servers"
	playerBucket  = "nexus_players"
	serverTTL     = 30 * time.Second
	playerTTL     = 60 * time.Second
	matchSubject  = "nexus.match.result"
	statsConsumer = "nexus-controlplane-stats"
)

// NATSBus publishes control-plane events and maintains a local JetStream KV view.
type NATSBus struct {
	conn       *nats.Conn
	js         jetstream.JetStream
	kv         jetstream.KeyValue
	match      jetstream.Stream
	consumer   jetstream.Consumer
	log        *slog.Logger
	synced     atomic.Bool
	matchReady atomic.Bool
	mu         sync.Mutex
	servers    map[string]heartbeatEntry
}

type heartbeatEntry struct {
	event   *v1.ServerHeartbeatEvent
	expires time.Time
}

// NewNATSBus binds to the shared buckets and provisions missing JetStream resources.
func NewNATSBus(ctx context.Context, conn *nats.Conn, log *slog.Logger) (*NATSBus, error) {
	js, err := jetstream.New(conn)
	if err != nil {
		return nil, err
	}
	if log == nil {
		log = slog.Default()
	}
	servers, err := ensureBucket(ctx, js, serverBucket, serverTTL)
	if err != nil {
		return nil, err
	}
	if _, err := ensureBucket(ctx, js, playerBucket, playerTTL); err != nil {
		return nil, err
	}
	match, err := ensureStream(ctx, js, "NEXUS_MATCH_RESULTS", matchSubject, 7*24*time.Hour)
	if err != nil {
		return nil, err
	}
	if _, err := ensureStream(ctx, js, "NEXUS_SNAPSHOT_DELETIONS", snapshotSubject, 30*24*time.Hour); err != nil {
		return nil, err
	}
	consumer, err := ensureConsumer(ctx, match)
	if err != nil {
		return nil, err
	}
	return &NATSBus{
		conn: conn, js: js, kv: servers, match: match, consumer: consumer, log: log,
		servers: make(map[string]heartbeatEntry),
	}, nil
}

func ensureBucket(ctx context.Context, js jetstream.JetStream, name string, ttl time.Duration) (jetstream.KeyValue, error) {
	kv, err := js.KeyValue(ctx, name)
	if errors.Is(err, jetstream.ErrBucketNotFound) {
		kv, err = js.CreateKeyValue(ctx, jetstream.KeyValueConfig{Bucket: name, TTL: ttl, History: 1})
		if errors.Is(err, jetstream.ErrBucketExists) {
			kv, err = js.KeyValue(ctx, name)
		}
	}
	if err != nil {
		return nil, fmt.Errorf("initialize NATS bucket %s: %w", name, err)
	}
	return kv, nil
}

func ensureStream(ctx context.Context, js jetstream.JetStream, name, subject string, ttl time.Duration) (jetstream.Stream, error) {
	existing, err := js.StreamNameBySubject(ctx, subject)
	if err == nil {
		return js.Stream(ctx, existing)
	}
	if !errors.Is(err, jetstream.ErrStreamNotFound) {
		return nil, fmt.Errorf("find stream for %s: %w", subject, err)
	}
	stream, err := js.CreateStream(ctx, jetstream.StreamConfig{
		Name: name, Subjects: []string{subject}, MaxAge: ttl, Storage: jetstream.FileStorage,
	})
	if err != nil {
		return nil, fmt.Errorf("initialize NATS stream for %s: %w", subject, err)
	}
	return stream, nil
}

func ensureConsumer(ctx context.Context, stream jetstream.Stream) (jetstream.Consumer, error) {
	config := jetstream.ConsumerConfig{
		Durable: statsConsumer, FilterSubject: matchSubject, AckPolicy: jetstream.AckExplicitPolicy,
		AckWait: 30 * time.Second, MaxAckPending: 64,
	}
	consumer, err := stream.CreateOrUpdateConsumer(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("initialize match result consumer: %w", err)
	}
	return consumer, nil
}

// Ready reports whether the local KV view has finished its initial synchronization.
func (b *NATSBus) Ready() bool { return b.conn.IsConnected() && b.synced.Load() && b.matchReady.Load() }

// Publish sends a protobuf event, or persists a snapshot deletion request in JetStream.
func (b *NATSBus) Publish(ctx context.Context, subject string, payload []byte) error {
	request, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if !b.conn.IsConnected() {
		return nats.ErrDisconnected
	}
	if subject == snapshotSubject {
		sum := sha256.Sum256(payload)
		_, err := b.js.Publish(request, subject, payload, jetstream.WithMsgID(hex.EncodeToString(sum[:])))
		return err
	}
	if err := b.conn.Publish(subject, payload); err != nil {
		return err
	}
	return b.conn.FlushWithContext(request)
}

// Servers returns an immutable snapshot of unexpired heartbeats.
func (b *NATSBus) Servers() []LiveServer {
	if !b.Ready() {
		return nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	now := time.Now()
	result := make([]LiveServer, 0, len(b.servers))
	for id, entry := range b.servers {
		if !entry.expires.After(now) {
			delete(b.servers, id)
			continue
		}
		result = append(result, LiveServer{Event: entry.event})
	}
	return result
}

// Run watches server heartbeats, invalidates cached routes, and ingests match results until canceled.
func (b *NATSBus) Run(ctx context.Context, service *Service) error {
	subscription, err := b.conn.Subscribe(lifecycleSubject, func(msg *nats.Msg) {
		var event v1.ServerLifecycleEvent
		if proto.Unmarshal(msg.Data, &event) == nil && event.Server != nil {
			service.hostCache.invalidate(event.Server.Id, event.Server.Hostnames...)
		}
	})
	if err != nil {
		return err
	}
	defer subscription.Unsubscribe()
	group, ctx := errgroup.WithContext(ctx)
	group.Go(func() error { return b.watchServers(ctx) })
	group.Go(func() error { return b.readMatches(ctx, service) })
	return group.Wait()
}

func (b *NATSBus) watchServers(ctx context.Context) error {
	for ctx.Err() == nil {
		if err := b.watchBucket(ctx); err != nil && ctx.Err() == nil {
			b.log.WarnContext(ctx, "server heartbeat watch interrupted", "error", err)
		}
		if !waitRetry(ctx) {
			break
		}
	}
	return nil
}

func (b *NATSBus) watchBucket(ctx context.Context) error {
	b.synced.Store(false)
	defer b.synced.Store(false)
	b.mu.Lock()
	clear(b.servers)
	b.mu.Unlock()
	watch, err := b.kv.WatchAll(ctx)
	if err != nil {
		return err
	}
	defer watch.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case entry, open := <-watch.Updates():
			if !open {
				return errors.New("NATS KV watch closed")
			}
			if entry == nil {
				b.synced.Store(true)
				continue
			}
			b.applyHeartbeat(entry)
		}
	}
}

func (b *NATSBus) applyHeartbeat(entry jetstream.KeyValueEntry) {
	b.mu.Lock()
	defer b.mu.Unlock()
	var event v1.ServerHeartbeatEvent
	if entry.Operation() != jetstream.KeyValuePut || proto.Unmarshal(entry.Value(), &event) != nil ||
		event.ServerId != entry.Key() || !validLabel(event.ServerId) || event.Heartbeat == nil {
		delete(b.servers, entry.Key())
		return
	}
	b.servers[event.ServerId] = heartbeatEntry{event: &event, expires: entry.Created().Add(serverTTL)}
}

func (b *NATSBus) readMatches(ctx context.Context, service *Service) error {
	consumer := b.consumer
	b.matchReady.Store(true)
	defer b.matchReady.Store(false)
	for ctx.Err() == nil {
		err := b.fetchMatches(ctx, consumer, service)
		b.matchReady.Store(err == nil)
		if err == nil {
			continue
		}
		if ctx.Err() != nil {
			break
		}
		b.log.WarnContext(ctx, "match result fetch interrupted", "error", err)
		if !waitRetry(ctx) {
			break
		}
		if errors.Is(err, jetstream.ErrConsumerDeleted) || errors.Is(err, jetstream.ErrConsumerNotFound) {
			request, cancel := context.WithTimeout(ctx, 5*time.Second)
			replacement, err := ensureConsumer(request, b.match)
			cancel()
			if err != nil {
				b.log.WarnContext(ctx, "rebind match result consumer", "error", err)
			} else {
				consumer = replacement
			}
		}
	}
	return nil
}

func (b *NATSBus) fetchMatches(ctx context.Context, consumer jetstream.Consumer, service *Service) error {
	batch, err := consumer.Fetch(16, jetstream.FetchMaxWait(time.Second))
	if err != nil {
		return err
	}
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case message, open := <-batch.Messages():
			if !open {
				return batch.Error()
			}
			b.handleMatch(ctx, message, service)
		}
	}
}

func (b *NATSBus) handleMatch(ctx context.Context, message jetstream.Msg, service *Service) {
	var event v1.MatchResultEvent
	err := proto.Unmarshal(message.Data(), &event)
	if err != nil {
		err = errInvalidMatch
	} else {
		request, cancel := context.WithTimeout(ctx, 5*time.Second)
		err = service.ingestMatch(request, &event)
		cancel()
	}
	switch {
	case err == nil:
		if err := message.Ack(); err != nil {
			b.log.WarnContext(ctx, "match result acknowledgement failed", "error", err)
		}
	case errors.Is(err, errInvalidMatch):
		b.log.WarnContext(ctx, "discarding invalid match result")
		_ = message.Term()
	default:
		b.log.WarnContext(ctx, "match result queued for retry", "error", err)
		_ = message.NakWithDelay(2 * time.Second)
	}
}

func waitRetry(ctx context.Context) bool {
	timer := time.NewTimer(time.Second)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}
