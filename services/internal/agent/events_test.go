package agent

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	natsserver "github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestPublishHeartbeatAndMatchResult(t *testing.T) {
	broker, err := natsserver.NewServer(&natsserver.Options{
		Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(),
	})
	if err != nil {
		t.Fatal(err)
	}
	go broker.Start()
	defer broker.Shutdown()
	if !broker.ReadyForConnections(5 * time.Second) {
		t.Fatal("NATS did not start")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", NatsUrl: broker.ClientURL()}}
	bus, err := connectEvents(ctx, cfg, testLogger())
	if err != nil {
		t.Fatal(err)
	}
	defer bus.conn.Close()
	sub, err := nats.Connect(broker.ClientURL())
	if err != nil {
		t.Fatal(err)
	}
	defer sub.Close()
	live, err := sub.SubscribeSync(heartbeatSubject + "test")
	if err != nil {
		t.Fatal(err)
	}
	if err := sub.FlushWithContext(ctx); err != nil {
		t.Fatal(err)
	}

	want := &pb.ServerHeartbeatEvent{
		ServerId: "test", At: timestamppb.Now(),
		Address:   &pb.Address{Host: "10.0.0.1", Port: minecraftPort},
		Heartbeat: &pb.InstanceHeartbeat{GameState: pb.GameState_GAME_STATE_WAITING, OpenSlots: 10},
	}
	go bus.serveHeartbeats(ctx, func() *pb.ServerHeartbeatEvent { return want })
	bus.heartbeat()
	assertPublished(t, ctx, live, want) // The control plane has yet to create the KV bucket.

	client, err := jetstream.New(sub)
	if err != nil {
		t.Fatal(err)
	}
	bucket, err := client.CreateKeyValue(ctx, jetstream.KeyValueConfig{Bucket: serverBucket, Storage: jetstream.MemoryStorage})
	if err != nil {
		t.Fatal(err)
	}
	bus.heartbeat()
	assertPublished(t, ctx, live, want)
	for {
		if entry, err := bucket.Get(ctx, "test"); err == nil {
			var got pb.ServerHeartbeatEvent
			if err := proto.Unmarshal(entry.Value(), &got); err != nil || !proto.Equal(&got, want) {
				t.Fatalf("KV heartbeat = %v, error = %v", &got, err)
			}
			break
		}
		timer := time.NewTimer(10 * time.Millisecond)
		select {
		case <-ctx.Done():
			timer.Stop()
			t.Fatal("heartbeat did not reach KV")
		case <-timer.C:
		}
	}

	local := newLocal(cfg, "127.0.0.1", bus)
	result := &pb.MatchResult{ResultId: "stable", GameType: "uhc", Mode: "solo"}
	request := connect.NewRequest(&pb.ReportMatchResultRequest{Result: result})
	if _, err := local.ReportMatchResult(ctx, request); connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("unpersisted result got successful RPC or wrong error: %v", err)
	}
	stream, err := client.CreateStream(ctx, jetstream.StreamConfig{
		Name: "MATCHES", Subjects: []string{matchSubject + ".*"}, Storage: jetstream.FileStorage,
	})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if _, err := local.ReportMatchResult(ctx, request); err != nil {
			t.Fatal(err)
		}
	}
	info, err := stream.Info(ctx)
	if err != nil || info.State.Msgs != 1 {
		t.Fatalf("RPC success must correspond to one stored result: %v, %v", info, err)
	}
	stored, err := stream.GetMsg(ctx, info.State.FirstSeq)
	if err != nil {
		t.Fatal(err)
	}
	var event pb.MatchResultEvent
	if err := proto.Unmarshal(stored.Data, &event); err != nil || event.GetServerId() != "test" || !proto.Equal(event.GetResult(), result) {
		t.Fatalf("unexpected stored result: %v, %v", &event, err)
	}
}

func TestMatchResultWaitsForStreamAcknowledgment(t *testing.T) {
	broker, err := natsserver.NewServer(&natsserver.Options{
		Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	go broker.Start()
	defer broker.Shutdown()
	if !broker.ReadyForConnections(5 * time.Second) {
		t.Fatal("NATS did not start")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "arena", NatsUrl: broker.ClientURL()}}
	bus, err := connectEvents(ctx, cfg, testLogger())
	if err != nil {
		t.Fatal(err)
	}
	defer bus.conn.Close()
	bus.ackWait = 200 * time.Millisecond
	local := newLocal(cfg, "127.0.0.1", bus)
	report := func(id string) error {
		_, err := local.ReportMatchResult(ctx, connect.NewRequest(&pb.ReportMatchResultRequest{
			Result: &pb.MatchResult{ResultId: id, GameType: "uhc", Mode: "solo"},
		}))
		return err
	}

	// A core subscriber receives the publish but is no stream: no PubAck ever arrives.
	observer, err := nats.Connect(broker.ClientURL())
	if err != nil {
		t.Fatal(err)
	}
	defer observer.Close()
	delivered, err := observer.SubscribeSync(matchSubject + ".arena")
	if err != nil {
		t.Fatal(err)
	}
	if err := observer.FlushWithContext(ctx); err != nil {
		t.Fatal(err)
	}
	started := time.Now()
	if err := report("first"); connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("result delivered without a stream acknowledgment returned %v", err)
	}
	if waited := time.Since(started); waited < bus.ackWait || waited > 3*time.Second {
		t.Fatalf("acknowledgment wait was %v, want about %v", waited, bus.ackWait)
	}
	if _, err := delivered.NextMsgWithContext(ctx); err != nil {
		t.Fatalf("the unacknowledged publish never left the agent: %v", err)
	}
	if err := delivered.Unsubscribe(); err != nil {
		t.Fatal(err)
	}

	// The plugin outbox retries with the same result ID once the stream exists.
	client, err := jetstream.New(observer)
	if err != nil {
		t.Fatal(err)
	}
	legacy, err := client.CreateStream(ctx, jetstream.StreamConfig{Name: "LEGACY", Subjects: []string{matchSubject}})
	if err != nil {
		t.Fatal(err)
	}
	if err := report("first"); err != nil {
		t.Fatalf("a control plane with only the role-wide subject must still acknowledge: %v", err)
	}
	if info, err := legacy.Info(ctx); err != nil || info.State.Msgs != 1 {
		t.Fatalf("legacy stream state = %v, %v", info, err)
	}
	scoped, err := client.CreateStream(ctx, jetstream.StreamConfig{Name: "SCOPED", Subjects: []string{matchSubject + ".*"}})
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"second", "second", "third"} {
		if err := report(id); err != nil {
			t.Fatal(err)
		}
	}
	if info, err := scoped.Info(ctx); err != nil || info.State.Msgs != 2 || info.State.NumSubjects != 1 {
		t.Fatalf("server-scoped stream state = %+v, %v", info, err)
	}
	if info, err := legacy.Info(ctx); err != nil || info.State.Msgs != 1 {
		t.Fatalf("scoped results leaked to the role-wide subject: %v, %v", info, err)
	}

	bus.conn.Close()
	if err := report("fourth"); connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("disconnected agent returned %v", err)
	}
}

func TestEventsReconnectAfterRejectedLogins(t *testing.T) {
	options := func(password string) *natsserver.Options {
		return &natsserver.Options{
			Host: "127.0.0.1", Port: -1, NoLog: true, NoSigs: true,
			Users: []*natsserver.User{{Username: "nexus-server-test", Password: password}},
		}
	}
	broker, err := natsserver.NewServer(options("issued"))
	if err != nil {
		t.Fatal(err)
	}
	go broker.Start()
	defer broker.Shutdown()
	if !broker.ReadyForConnections(5 * time.Second) {
		t.Fatal("NATS did not start")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	address := broker.Addr().String()
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", NatsUrl: "nats://nexus-server-test:issued@" + address}}
	bus, err := connectEvents(ctx, cfg, testLogger())
	if err != nil {
		t.Fatal(err)
	}
	defer bus.conn.Close()
	if prefix := bus.conn.NewRespInbox(); !strings.HasPrefix(prefix, "_INBOX.nexus-server-test.") {
		t.Fatalf("per-server login uses reply inbox %q", prefix)
	}
	wait := func(description string, check func() bool) {
		t.Helper()
		for !check() {
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v", description, ctx.Err())
			case <-time.After(20 * time.Millisecond):
			}
		}
	}
	wait("connected", bus.conn.IsConnected)

	// The broker stops accepting the login, as it does while the control plane
	// cannot authorize it. Repeated rejections must not close the connection.
	rejected := options("unavailable")
	rejected.Port = broker.Addr().(*net.TCPAddr).Port
	if err := broker.ReloadOptions(rejected); err != nil {
		t.Fatal(err)
	}
	wait("disconnected by the broker", func() bool { return !bus.conn.IsConnected() })
	time.Sleep(5 * time.Second) // Spans more than two rejected reconnect attempts.
	if bus.conn.IsClosed() {
		t.Fatal("rejected logins ended the agent's reconnect attempts")
	}
	accepted := options("issued")
	accepted.Port = rejected.Port
	if err := broker.ReloadOptions(accepted); err != nil {
		t.Fatal(err)
	}
	wait("reconnected once the login is accepted again", bus.conn.IsConnected)
}

func assertPublished(t *testing.T, ctx context.Context, sub *nats.Subscription, want proto.Message) {
	t.Helper()
	message, err := sub.NextMsgWithContext(ctx)
	if err != nil {
		t.Fatal(err)
	}
	got := want.ProtoReflect().New().Interface()
	if err := proto.Unmarshal(message.Data, got); err != nil || !proto.Equal(got, want) {
		t.Fatalf("published %v, error = %v, want %v", got, err, want)
	}
}
