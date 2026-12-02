package social

import (
	"context"
	"crypto/ed25519"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type publishFunc func(context.Context, string, []byte) error

func (p publishFunc) Publish(ctx context.Context, subject string, payload []byte) error {
	return p(ctx, subject, payload)
}

func TestSocialNATSDeliveryAndGuildXP(t *testing.T) {
	t.Run("memory", func(t *testing.T) { testSocialNATSDeliveryAndGuildXP(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) { testSocialNATSDeliveryAndGuildXP(t, testPostgres(t)) })
}

func testSocialNATSDeliveryAndGuildXP(t *testing.T, store Store) {
	broker, err := server.NewServer(&server.Options{Host: "127.0.0.1", Port: -1,
		JetStream: true, StoreDir: t.TempDir()})
	require.NoError(t, err)
	go broker.Start()
	t.Cleanup(func() {
		broker.Shutdown()
		broker.WaitForShutdown()
	})
	require.True(t, broker.ReadyForConnections(5*time.Second))
	connectNATS := func() *nats.Conn {
		conn, err := nats.Connect(broker.ClientURL())
		require.NoError(t, err)
		t.Cleanup(conn.Close)
		return conn
	}
	control := connectNATS()
	js, err := jetstream.New(control)
	require.NoError(t, err)
	stream, err := js.CreateStream(t.Context(), jetstream.StreamConfig{
		Name: matchresult.Stream, Subjects: []string{matchresult.Subjects},
	})
	require.NoError(t, err)
	edges := make([]*nats.Subscription, 0, 2)
	for range 2 {
		conn := connectNATS()
		sub, err := conn.SubscribeSync(eventSubject)
		require.NoError(t, err)
		require.NoError(t, conn.FlushTimeout(time.Second))
		edges = append(edges, sub)
	}

	f := newFixture(t, store)
	public, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	leader, stop := context.WithCancel(t.Context())
	exit := make(chan error, 1)
	go func() {
		exit <- f.service.Run(leader, publishFunc(func(ctx context.Context, subject string, payload []byte) error {
			if err := control.Publish(subject, payload); err != nil {
				return err
			}
			return control.FlushWithContext(ctx)
		}), control, public)
	}()
	t.Cleanup(func() {
		stop()
		select {
		case err := <-exit:
			require.NoError(t, err)
		case <-time.After(5 * time.Second):
			t.Error("social worker did not shut down")
		}
	})

	response, err := f.dm(t, alexID, "Steve", "cross-proxy")
	require.NoError(t, err)
	for _, edge := range edges {
		message, err := edge.NextMsg(5 * time.Second)
		require.NoError(t, err)
		event := &v1.SocialEvent{}
		require.NoError(t, proto.Unmarshal(message.Data, event))
		require.Equal(t, response.Msg.EvidenceRef, event.EvidenceRef)
		require.Equal(t, []string{steveID}, event.RecipientUuids)
	}

	guild, err := f.guild(t, alexID, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CREATE, "", "Cross Proxy", "CP", "")
	require.NoError(t, err)
	result := &v1.MatchResultEvent{ServerId: "skywars-1", At: timestamppb.New(f.now.Add(time.Second)),
		Result: &v1.MatchResult{ResultId: "same-match", DurationSeconds: 45, Participants: []*v1.PlayerRef{{Uuid: alexID}, {Uuid: steveID}}}}
	payload, err := proto.Marshal(result)
	require.NoError(t, err)
	_, err = js.Publish(t.Context(), matchresult.Prefix+result.ServerId, payload)
	require.NoError(t, err)
	for range 2 {
		require.NoError(t, matchresult.Publish(t.Context(), js, private, result))
	}
	result.Result.ResultId, result.Result.DurationSeconds = "short", 20
	require.NoError(t, matchresult.Publish(t.Context(), js, private, result))

	require.Eventually(t, func() bool {
		consumer, err := stream.Consumer(t.Context(), matchConsumer)
		if err != nil {
			return false
		}
		info, err := consumer.Info(t.Context())
		return err == nil && info.Delivered.Stream == 3 && info.NumAckPending == 0
	}, 5*time.Second, 25*time.Millisecond)
	require.NoError(t, f.service.store.read(t.Context(), func(tx transaction) error {
		got, err := guildByID(tx, guild.Id)
		require.NoError(t, err)
		require.Equal(t, f.service.cfg.GuildXPPerMatch, got.Xp)
		return nil
	}))
}
