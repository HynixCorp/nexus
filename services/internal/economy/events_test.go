package economy

import (
	"context"
	"io"
	"log/slog"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	natsserver "github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestMatchWorkerUsesDurableAndChecksServerSubject(t *testing.T) {
	broker, err := natsserver.NewServer(&natsserver.Options{
		Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true,
	})
	require.NoError(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	require.True(t, broker.ReadyForConnections(3*time.Second))
	conn, err := nats.Connect(broker.ClientURL())
	require.NoError(t, err)
	t.Cleanup(conn.Close)
	js, err := jetstream.New(conn)
	require.NoError(t, err)
	stream, err := js.CreateStream(t.Context(), jetstream.StreamConfig{
		Name: matchStream, Subjects: []string{matchSubject, matchSubject + ".*"}, Storage: jetstream.MemoryStorage,
	})
	require.NoError(t, err)

	store := NewMemoryStore()
	service := fixture(t, store)
	ctx, cancel := context.WithCancel(t.Context())
	finished := make(chan error, 1)
	go func() { finished <- service.RunMatchRewards(ctx, conn, slog.New(slog.NewTextHandler(io.Discard, nil))) }()
	t.Cleanup(func() {
		cancel()
		select {
		case err := <-finished:
			require.NoError(t, err)
		case <-time.After(3 * time.Second):
			t.Error("match worker stopped too slowly")
		}
	})

	publish := func(subject, result, player string) {
		t.Helper()
		event, err := proto.Marshal(&v1.MatchResultEvent{
			ServerId: "game-1", At: timestamppb.New(service.now()),
			Result: &v1.MatchResult{ResultId: result, GameType: "uhc", DurationSeconds: 120,
				Participants: []*v1.PlayerRef{{Uuid: player}}},
		})
		require.NoError(t, err)
		_, err = js.Publish(t.Context(), subject, event)
		require.NoError(t, err)
	}
	publish(matchSubject+".mismatch", "invalid", bob)
	publish(matchSubject+".game-1", "ok", alice)
	publish(matchSubject, "ok", alice)
	require.Eventually(t, func() bool {
		consumer, err := stream.Consumer(t.Context(), matchConsumer)
		if err != nil {
			return false
		}
		info, err := consumer.Info(t.Context())
		return err == nil && info.AckFloor.Stream == 3
	}, 5*time.Second, 25*time.Millisecond)
	balance(t, store, alice, 15, 0)
	balance(t, store, bob, 0, 0)
}
