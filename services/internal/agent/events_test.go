package agent

import (
	"context"
	"errors"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	natsserver "github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestPublishHeartbeat(t *testing.T) {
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

}

func TestReportMatchUsesCurrentTokenAndPreservesResult(t *testing.T) {
	tokenPath := filepath.Join(t.TempDir(), "token")
	require.NoError(t, os.WriteFile(tokenPath, []byte("initial"), 0600))
	t.Setenv(workload.TokenFileVariable, tokenPath)
	received := make(chan *connect.Request[pb.MatchResultEvent], 2)
	var ready atomic.Bool
	upstream := httptest.NewServer(connect.NewUnaryHandler(matchresult.Procedure,
		func(_ context.Context, req *connect.Request[pb.MatchResultEvent]) (*connect.Response[pb.ReportMatchResultResponse], error) {
			received <- req
			if !ready.Load() {
				return nil, connect.NewError(connect.CodeUnavailable, errors.New("JetStream unavailable"))
			}
			return connect.NewResponse(&pb.ReportMatchResultResponse{}), nil
		}))
	defer upstream.Close()
	t.Setenv("NEXUS_CONTROLPLANE_URL", upstream.URL)
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "arena", ControlplaneUrl: upstream.URL}}
	local := newLocal(cfg, "127.0.0.1", nil)
	require.NoError(t, local.relayControlPlane(cfg, testLogger()))
	local.matchTokens.refresh = 0
	result := &pb.MatchResult{ResultId: "stable", GameType: "uhc", Mode: "solo", FinishedAt: timestamppb.Now()}
	_, err := local.ReportMatchResult(t.Context(), connect.NewRequest(&pb.ReportMatchResultRequest{Result: result}))
	require.Equal(t, connect.CodeUnavailable, connect.CodeOf(err))
	first := <-received
	require.Equal(t, "Bearer initial", first.Header().Get("Authorization"))
	require.Equal(t, "arena", first.Msg.ServerId)
	require.True(t, proto.Equal(result.FinishedAt, first.Msg.At))

	require.NoError(t, os.WriteFile(tokenPath, []byte("rotated"), 0600))
	ready.Store(true)
	_, err = local.ReportMatchResult(t.Context(), connect.NewRequest(&pb.ReportMatchResultRequest{Result: result}))
	require.NoError(t, err)
	second := <-received
	require.Equal(t, "Bearer rotated", second.Header().Get("Authorization"))
	require.True(t, proto.Equal(first.Msg, second.Msg))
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
