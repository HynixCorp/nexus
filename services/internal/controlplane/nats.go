package controlplane

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
)

const (
	serverBucket = "nexus_servers"
	playerBucket = "nexus_players"
	serverTTL    = 30 * time.Second
	playerTTL    = 60 * time.Second
	matchSubject = "nexus.match.result"
	matchScoped  = matchSubject + ".*"
	// Paper enforces mutes and surfaces reports from these moderation events.
	punishmentSubject = "nexus.moderation.punishment"
	reportSubject     = "nexus.moderation.report"
	statsConsumer     = "nexus-controlplane-stats"
)

// NATSBus publishes control-plane events and maintains a local JetStream KV view.
type NATSBus struct {
	conn          *nats.Conn
	js            jetstream.JetStream
	kv            jetstream.KeyValue
	playerKV      jetstream.KeyValue
	match         jetstream.Stream
	consumer      jetstream.Consumer
	log           *slog.Logger
	synced        atomic.Bool
	playerSync    atomic.Bool
	matchReady    atomic.Bool
	mu            sync.Mutex
	servers       map[string]heartbeatEntry
	players       map[string]locationEntry
	locationSweep time.Time
	matchHistory  map[string][]matchPresence
	matchKey      ed25519.PublicKey
}

type heartbeatEntry struct {
	event   *v1.ServerHeartbeatEvent
	expires time.Time
}

type locationEntry struct {
	location *v1.PlayerLocation
	serverID string
	expires  time.Time
	since    time.Time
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
	players, err := ensureBucket(ctx, js, playerBucket, playerTTL)
	if err != nil {
		return nil, err
	}
	if _, err := ensureMatchStream(ctx, js); err != nil {
		return nil, err
	}
	match, err := ensureStream(ctx, js, matchresult.Stream, matchresult.Subjects, 7*24*time.Hour)
	if err != nil {
		return nil, err
	}
	if stream := match.CachedInfo().Config.Name; stream != matchresult.Stream {
		return nil, fmt.Errorf("verified match subjects are captured by %s, expected %s", stream, matchresult.Stream)
	}
	sessions, err := ensureStream(ctx, js, sessionresult.Stream, sessionresult.Subjects, 7*24*time.Hour)
	if err != nil {
		return nil, err
	}
	if stream := sessions.CachedInfo().Config.Name; stream != sessionresult.Stream {
		return nil, fmt.Errorf("verified session subjects are captured by %s, expected %s", stream, sessionresult.Stream)
	}
	if _, err := ensureStream(ctx, js, "NEXUS_SNAPSHOT_DELETIONS", snapshotSubject, 30*24*time.Hour); err != nil {
		return nil, err
	}
	consumer, err := ensureConsumer(ctx, match)
	if err != nil {
		return nil, err
	}
	return &NATSBus{
		conn: conn, js: js, kv: servers, playerKV: players, match: match, consumer: consumer, log: log,
		servers: make(map[string]heartbeatEntry), players: make(map[string]locationEntry), matchHistory: make(map[string][]matchPresence),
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

// ensureMatchStream makes the result stream also capture the per-server
// subjects nexus.match.result.<id>, which a per-server broker login can publish.
func ensureMatchStream(ctx context.Context, js jetstream.JetStream) (jetstream.Stream, error) {
	stream, err := ensureStream(ctx, js, "NEXUS_MATCH_RESULTS", matchSubject, 7*24*time.Hour)
	if err != nil {
		return nil, err
	}
	cfg := stream.CachedInfo().Config
	if slices.Contains(cfg.Subjects, matchScoped) || slices.Contains(cfg.Subjects, matchSubject+".>") ||
		slices.Contains(cfg.Subjects, "nexus.match.>") || slices.Contains(cfg.Subjects, "nexus.>") {
		return stream, nil
	}
	cfg.Subjects = append(slices.Clone(cfg.Subjects), matchScoped)
	if _, err := js.UpdateStream(ctx, cfg); err != nil {
		return nil, fmt.Errorf("enable server-scoped match results on stream %s: %w", cfg.Name, err)
	}
	return stream, nil
}

func ensureConsumer(ctx context.Context, stream jetstream.Stream) (jetstream.Consumer, error) {
	config := jetstream.ConsumerConfig{
		Durable: statsConsumer, FilterSubject: matchresult.Subjects, AckPolicy: jetstream.AckExplicitPolicy,
		AckWait: 30 * time.Second, MaxAckPending: 64,
	}
	consumer, err := stream.CreateOrUpdateConsumer(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("initialize match result consumer: %w", err)
	}
	return consumer, nil
}

// Ready reports whether the local KV view has finished its initial synchronization.
func (b *NATSBus) Ready() bool {
	return b.conn.IsConnected() && b.synced.Load() && b.playerSync.Load() && b.matchReady.Load()
}

// PlayerServer returns the last unexpired backend reported by the player's proxy.
func (b *NATSBus) PlayerServer(playerID string) string {
	if !b.playerSync.Load() || !b.conn.IsConnected() {
		return ""
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	entry := b.players[playerID]
	if !entry.expires.After(time.Now()) {
		return ""
	}
	return entry.serverID
}

// BedrockPlayer reports the current proxy-authenticated edition of a connected player.
func (b *NATSBus) BedrockPlayer(playerID string) bool {
	return (SocialDirectory{Bus: b}).Location(playerID).GetBedrock()
}

// Publish sends a protobuf event, or persists a snapshot deletion request in JetStream.
func (b *NATSBus) Publish(ctx context.Context, subject string, payload []byte) error {
	request, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if err := request.Err(); err != nil {
		return err
	}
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
func (b *NATSBus) Run(ctx context.Context, service *Service, matchKey ed25519.PublicKey) error {
	b.matchKey = matchKey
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
	group.Go(func() error {
		return b.watchKV(ctx, b.kv, &b.synced, b.applyHeartbeat, func() { clear(b.servers) })
	})
	group.Go(func() error {
		return b.watchKV(ctx, b.playerKV, &b.playerSync, b.applyLocation, b.resetPlayerView)
	})
	group.Go(func() error { return b.readMatches(ctx, service) })
	return group.Wait()
}

func (b *NATSBus) watchKV(ctx context.Context, kv jetstream.KeyValue, synced *atomic.Bool,
	apply func(jetstream.KeyValueEntry), clearEntries func(),
) error {
	for ctx.Err() == nil {
		if err := b.watchBucket(ctx, kv, synced, apply, clearEntries); err != nil && ctx.Err() == nil {
			b.log.WarnContext(ctx, "NATS KV watch interrupted", "bucket", kv.Bucket(), "error", err)
		}
		if !waitRetry(ctx) {
			break
		}
	}
	return nil
}

func (b *NATSBus) watchBucket(ctx context.Context, kv jetstream.KeyValue, synced *atomic.Bool,
	apply func(jetstream.KeyValueEntry), clearEntries func(),
) error {
	synced.Store(false)
	defer synced.Store(false)
	b.mu.Lock()
	clearEntries()
	b.mu.Unlock()
	watch, err := kv.WatchAll(ctx)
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
				synced.Store(true)
				continue
			}
			apply(entry)
		}
	}
}

func (b *NATSBus) applyLocation(entry jetstream.KeyValueEntry) {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := time.Now()
	if now.After(b.locationSweep) {
		for player, previous := range b.players {
			if !previous.expires.After(now) {
				b.closeMatchPresence(player, previous.expires)
				delete(b.players, player)
			}
		}
		b.pruneMatchPresence(now)
		b.locationSweep = now.Add(playerTTL)
	}
	player, at := entry.Key(), entry.Created()
	var location v1.PlayerLocation
	if entry.Operation() != jetstream.KeyValuePut || proto.Unmarshal(entry.Value(), &location) != nil ||
		location.GetPlayer().GetUuid() != player || !validLabel(location.GetServerId()) {
		b.closeMatchPresence(player, at)
		delete(b.players, player)
		return
	}
	since := at
	if previous, exists := b.players[player]; exists {
		if previous.serverID == location.ServerId && previous.location.SessionId == location.SessionId && !at.After(previous.expires) {
			since = previous.since
		} else {
			b.closeMatchPresence(player, at)
		}
	}
	b.players[player] = locationEntry{location: &location, serverID: location.ServerId, expires: at.Add(playerTTL), since: since}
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
	event, err := matchresult.Decode(b.matchKey, message)
	if err == nil {
		request, cancel := context.WithTimeout(ctx, 5*time.Second)
		err = service.ingestVerifiedMatch(request, event)
		cancel()
	}
	switch {
	case err == nil:
		if err := message.Ack(); err != nil {
			b.log.WarnContext(ctx, "match result acknowledgement failed", "error", err)
		}
	case errors.Is(err, matchresult.ErrInvalid), errors.Is(err, errInvalidMatch):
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
