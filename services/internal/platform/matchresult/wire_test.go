package matchresult

import (
	"crypto/ed25519"
	"encoding/base64"
	"testing"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

type signedFixture struct {
	jetstream.Msg
	wire *nats.Msg
}

func (m signedFixture) Headers() nats.Header { return m.wire.Header }
func (m signedFixture) Data() []byte         { return m.wire.Data }
func (m signedFixture) Subject() string      { return m.wire.Subject }

func TestDecodeLegacyArenaEligibility(t *testing.T) {
	public, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	event := &v1.MatchResultEvent{ServerId: "cup-test-1-1-1", Result: &v1.MatchResult{
		DurationSeconds: 3, Participants: []*v1.PlayerRef{{Uuid: "a"}, {Uuid: "b"}},
	}}
	message := func() signedFixture {
		payload, err := proto.Marshal(event)
		require.NoError(t, err)
		wire := nats.NewMsg(Prefix + event.ServerId)
		wire.Data = payload
		wire.Header.Set(signatureHeader, base64.RawStdEncoding.EncodeToString(ed25519.Sign(private, signedPayload(payload))))
		return signedFixture{wire: wire}
	}
	_, err = Decode(public, message())
	require.ErrorIs(t, err, ErrInvalid)
	_, err = decodeSigned(public, message())
	require.NoError(t, err)
	event.Result.DurationSeconds = 15
	_, err = Decode(public, message())
	require.NoError(t, err)
}
