package controlplane

import (
	"context"
	"crypto/ed25519"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestJetStreamBucketsHeartbeatAndMatchAggregation(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
	defer cancel()
	natsServer, err := server.NewServer(&server.Options{
		Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true,
	})
	must(t, err)
	go natsServer.Start()
	defer natsServer.WaitForShutdown()
	defer natsServer.Shutdown()
	if !natsServer.ReadyForConnections(3 * time.Second) {
		t.Fatal("embedded NATS failed to become ready")
	}
	conn, err := platform.ConnectNATS(natsServer.ClientURL(), "controlplane-test")
	must(t, err)
	defer conn.Close()
	bus, err := NewNATSBus(ctx, conn, quietLogger())
	must(t, err)
	s, _ := testService(t)
	s.bus = bus
	busCtx, stopBus := context.WithCancel(ctx)
	done := make(chan error, 1)
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	go func() { done <- bus.Run(busCtx, s, public) }()
	defer func() { stopBus(); must(t, <-done) }()
	eventually(t, ctx, "KV watcher ready", bus.Ready)
	for bucket, want := range map[string]time.Duration{serverBucket: 30 * time.Second, playerBucket: time.Minute} {
		kv, err := bus.js.KeyValue(ctx, bucket)
		must(t, err)
		status, err := kv.Status(ctx)
		must(t, err)
		if status.TTL() != want {
			t.Fatalf("%s TTL = %v, want %v", bucket, status.TTL(), want)
		}
	}
	instance := heartbeat("test-game", "skywars-solo", "", false, waiting, 0, 8)
	raw, err := proto.Marshal(instance.Event)
	must(t, err)
	_, err = bus.kv.Put(ctx, instance.Event.ServerId, raw)
	must(t, err)
	eventually(t, ctx, "read from KV", func() bool {
		servers := bus.Servers()
		return len(servers) == 1 && proto.Equal(servers[0].Event, instance.Event)
	})
	must(t, bus.kv.Delete(ctx, instance.Event.ServerId))
	eventually(t, ctx, "remove from KV", func() bool { return len(bus.Servers()) == 0 })

	now := time.Now()
	s.now = func() time.Time { return now }
	instance.Ready = true
	key := queueKey{game: "skywars", mode: "solo"}
	var queued string
	must(t, s.store.WriteMatches(ctx, func(tx transaction) error {
		var err error
		queued, _, err = enqueueMatchTicket(tx, key, []*v1.PlayerRef{{Uuid: ownerID}}, now, s.config.TicketTimeout, queueOrdering{})
		return err
	}))
	must(t, s.assignTickets(ctx, []LiveServer{instance})) // No proxy subscriber yet.
	subscription, err := conn.SubscribeSync(assignmentSubject)
	must(t, err)
	defer subscription.Unsubscribe()
	must(t, conn.FlushWithContext(ctx))
	now = now.Add(time.Second)
	must(t, s.assignTickets(ctx, []LiveServer{instance}))
	message, err := subscription.NextMsgWithContext(ctx)
	must(t, err)
	var assignment v1.PlayerAssignmentEvent
	must(t, proto.Unmarshal(message.Data, &assignment))
	if assignment.TicketId != queued || assignment.ServerId != instance.Event.ServerId {
		t.Fatalf("retried assignment = %v", &assignment)
	}
	location := &v1.PlayerLocation{Player: &v1.PlayerRef{Uuid: ownerID}, ProxyId: "edge-7bf4", ServerId: assignment.ServerId}
	raw, err = proto.Marshal(location)
	must(t, err)
	_, err = bus.playerKV.Put(ctx, ownerID, raw)
	must(t, err)
	eventually(t, ctx, "player location synced", func() bool { return bus.PlayerServer(ownerID) == assignment.ServerId })
	must(t, s.assignTickets(ctx, []LiveServer{instance}))
	must(t, s.store.Read(ctx, func(tx transaction) error {
		active, err := matchTicketFor(tx, ownerID)
		if active.id != "" {
			t.Error("target location did not confirm ticket")
		}
		return err
	}))
	must(t, bus.playerKV.Delete(ctx, ownerID))
	eventually(t, ctx, "offline player cleared", func() bool { return bus.PlayerServer(ownerID) == "" })

	proxy := asRole(ctx, "proxy", "proxy:*")
	_, err = s.TouchProfile(proxy, connect.NewRequest(&v1.TouchProfileRequest{
		Player: &v1.PlayerRef{Uuid: ownerID, Name: "First"}, ProxyId: "edge-7bf4",
	}))
	must(t, err)
	event := &v1.MatchResultEvent{
		ServerId: instance.Event.ServerId, At: timestamppb.Now(),
		Result: &v1.MatchResult{GameType: "skywars", Mode: "solo", ResultId: "first",
			Participants: []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: friendID}}, Stats: map[string]*v1.StatDeltas{
				ownerID:  {Deltas: map[string]int64{"wins": 1, "kills": 4}},
				friendID: {Deltas: map[string]int64{"wins": 0, "kills": 2}},
			}},
	}
	payload, err := proto.Marshal(event)
	must(t, err)
	// A broker publisher has neither a trusted subject nor a valid signature.
	must(t, conn.Publish(matchSubject, payload))
	_, err = bus.js.Publish(ctx, matchresult.Prefix+event.ServerId, payload)
	must(t, err)
	for _, id := range []string{"first", "first", "second", "second"} {
		event.Result.ResultId = id
		must(t, bus.publishVerifiedMatch(ctx, private, event))
	}
	event.ServerId = "other-game"
	must(t, bus.publishVerifiedMatch(ctx, private, event))
	original, err := bus.match.GetLastMsgForSubject(ctx, matchresult.Prefix+"other-game")
	must(t, err)
	for _, subject := range []string{matchresult.Prefix + "wrong-server", original.Subject} {
		forged := nats.NewMsg(subject)
		forged.Header = original.Header
		forged.Header.Del(nats.MsgIdHdr)
		forged.Data = original.Data
		if subject == original.Subject {
			event.Result.ResultId = "tampered"
			forged.Data, err = proto.Marshal(event)
			must(t, err)
		}
		_, err = bus.js.PublishMsg(ctx, forged)
		must(t, err)
	}
	eventually(t, ctx, "consume and acknowledge verified results", func() bool {
		state, err := bus.consumer.Info(ctx)
		return err == nil && state.NumPending == 0 && state.AckFloor.Stream >= 6
	})
	count, err := s.VerifiedGamesPlayed(ctx, ownerID)
	must(t, err)
	if count != 3 {
		t.Fatalf("verified participation = %d, want 3", count)
	}
	stats, err := s.GetStats(proxy, connect.NewRequest(&v1.GetStatsRequest{Uuid: ownerID, GameType: "skywars"}))
	must(t, err)
	if entries := stats.Msg.Stats.Stats; len(entries) != 2 || entries[0].Key != "kills" || entries[0].Value != 12 || entries[1].Value != 3 {
		t.Fatalf("stats were duplicated or lost: %v", stats.Msg)
	}
	leaders, err := s.Leaderboard(proxy, connect.NewRequest(&v1.LeaderboardRequest{GameType: "skywars", StatKey: "kills"}))
	must(t, err)
	if list := leaders.Msg.Entries; len(list) != 2 || list[0].Rank != 1 || list[0].Player.Name != "First" || list[1].Value != 6 {
		t.Fatalf("unexpected leaderboard: %v", leaders.Msg)
	}
	deletion := []byte(`{"server_id":"srv-example","snapshot_prefix":"servers/srv-example/"}`)
	must(t, bus.Publish(ctx, snapshotSubject, deletion))
	must(t, bus.Publish(ctx, snapshotSubject, deletion))
	stream, err := bus.js.Stream(ctx, "NEXUS_SNAPSHOT_DELETIONS")
	must(t, err)
	info, err := stream.Info(ctx)
	must(t, err)
	if info.State.Msgs != 1 {
		t.Fatalf("durable cleanup request count %d, want 1", info.State.Msgs)
	}
}

func eventually(t *testing.T, ctx context.Context, description string, check func() bool) {
	t.Helper()
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for !check() {
		select {
		case <-ticker.C:
		case <-ctx.Done():
			t.Fatalf("%s: %v", description, ctx.Err())
		}
	}
}
