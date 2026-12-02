package sessionresult

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"io"
	"log/slog"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestVerifiedSessionStreamRejectsForgedAndWrongSubjectMessages(t *testing.T) {
	broker, err := server.NewServer(&server.Options{
		Host: "127.0.0.1", Port: -1, JetStream: true, StoreDir: t.TempDir(), NoLog: true, NoSigs: true,
	})
	require.NoError(t, err)
	go broker.Start()
	t.Cleanup(func() { broker.Shutdown(); broker.WaitForShutdown() })
	require.True(t, broker.ReadyForConnections(5*time.Second))
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	conn, err := nats.Connect(broker.ClientURL())
	require.NoError(t, err)
	defer conn.Close()
	js, err := jetstream.New(conn)
	require.NoError(t, err)
	_, err = js.CreateStream(ctx, jetstream.StreamConfig{Name: Stream, Subjects: []string{Subjects}})
	require.NoError(t, err)
	public, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	_, foreign, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	event := &v1.VerifiedSessionResult{
		ServerId: "kitpvp-1", GameType: "kitpvp", Mode: "ffa", WindowStart: timestamppb.New(time.Now().Truncate(time.Minute)),
		Players: map[string]*v1.SessionPlayerResult{
			"fe117020-87cc-4772-92b7-497ded690ad3": {PresentSeconds: 60, Stats: &v1.StatDeltas{Deltas: map[string]int64{"kills": 1}}},
		},
	}
	data, err := proto.Marshal(event)
	require.NoError(t, err)
	send := func(subject string, key ed25519.PrivateKey) {
		msg := nats.NewMsg(subject)
		msg.Data = data
		msg.Header.Set(signatureHeader, base64.RawStdEncoding.EncodeToString(ed25519.Sign(key, signedPayload(data))))
		_, err := js.PublishMsg(ctx, msg)
		require.NoError(t, err)
	}
	send(Prefix+event.ServerId, foreign)
	send(Prefix+"wrong-realm", private)
	require.NoError(t, Publish(ctx, js, private, Prefix+event.ServerId, data))
	// A retry after a lost PubAck is deduplicated by JetStream.
	require.NoError(t, Publish(ctx, js, private, Prefix+event.ServerId, data))
	stream, err := js.Stream(ctx, Stream)
	require.NoError(t, err)
	info, err := stream.Info(ctx)
	require.NoError(t, err)
	require.EqualValues(t, 3, info.State.Msgs)

	applied := make(chan *v1.VerifiedSessionResult, 3)
	done := make(chan error, 1)
	go func() {
		done <- Run(ctx, conn, public, "test-session", func(_ context.Context, verified *v1.VerifiedSessionResult) error {
			applied <- verified
			return nil
		}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	}()
	select {
	case got := <-applied:
		require.True(t, proto.Equal(event, got))
	case <-ctx.Done():
		t.Fatal("valid session was never delivered")
	}
	cancel()
	require.NoError(t, <-done)
	require.Empty(t, applied)
}
