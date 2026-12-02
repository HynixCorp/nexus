package growth

import (
	"bufio"
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestVotifierV2KnownHMAC(t *testing.T) {
	const challenge = "fixed-challenge"
	const payload = `{"serviceName":"Example","username":"Notch","address":"192.0.2.17","timestamp":"1796198400000","challenge":"fixed-challenge"}`
	const signature = "VTrSEBqLHUowrl+Q2srjaGLoNA3MhshkXyJ2V6lqqt8="
	sites := map[string]VoteSite{"Example": {ID: "example", token: []byte("known-votifier-token")}}
	cases := []struct {
		name, payload, signature, challenge string
		valid                               bool
	}{
		{"known vector", payload, signature, challenge, true},
		{"wrong challenge", payload, signature, "different-session", false},
		{"bad signature", payload, "YXNkZg==", challenge, false},
		{"altered bytes", payload + " ", signature, challenge, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body, err := json.Marshal(map[string]string{"payload": tc.payload, "signature": tc.signature})
			if err != nil {
				t.Fatal(err)
			}
			frame := bytes.NewBuffer(binary.BigEndian.AppendUint16(nil, uint16(len(body))))
			frame.Write(body)
			vote, err := readV2(frame, tc.challenge, sites)
			if (err == nil) != tc.valid {
				t.Fatalf("valid=%v, err=%v", tc.valid, err)
			}
			if tc.valid && (vote.site.ID != "example" || vote.username != "Notch" || vote.cast.Unix() != 1796198400) {
				t.Fatalf("unexpected vote: %+v", vote)
			}
		})
	}
}

func TestVotifierV1RSAAndSender(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	ciphertext, err := rsa.EncryptPKCS1v15(rand.Reader, &key.PublicKey, []byte("VOTE\nExample\nNotch\n192.0.2.17\n1796198400\n")) //nolint:staticcheck // Encodes a Votifier v1 vote.
	if err != nil {
		t.Fatal(err)
	}
	sites := map[string]VoteSite{"Example": {ID: "example", prefixes: []netip.Prefix{netip.MustParsePrefix("198.51.100.5/32")}}}
	for _, tc := range []struct {
		name, source string
		block        []byte
		valid        bool
	}{
		{"known vote fields", "198.51.100.5", ciphertext, true},
		{"forged sender", "192.0.2.17", ciphertext, false},
		{"short ciphertext", "198.51.100.5", ciphertext[:255], false},
		{"invalid ciphertext", "198.51.100.5", make([]byte, 256), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			vote, err := readV1(bytes.NewReader(tc.block), key, netip.MustParseAddr(tc.source), sites)
			if (err == nil) != tc.valid {
				t.Fatalf("valid=%v, err=%v", tc.valid, err)
			}
			if tc.valid && (vote.site.ID != "example" || vote.username != "Notch" || !vote.cast.Equal(time.Unix(1796198400, 0))) {
				t.Fatalf("unexpected vote: %+v", vote)
			}
		})
	}
}

func TestVotifierTCPResigningReplay(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	now := time.Now()
	site := VoteSite{ID: "example", Service: "Example", DisplayName: "Example", URL: "https://example.com/vote",
		token: []byte("known-votifier-token"), CooldownMinutes: 60, RewardCoins: 10}
	config := DefaultConfig()
	config.VoteSites = []VoteSite{site}
	grant := grants{}
	service := testService(t, NewMemoryStore(), config, Dependencies{Granter: grant}, &now)
	ctx := t.Context()
	done := make(chan struct{})
	go func() {
		defer close(done)
		for range 2 {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			service.receiveVote(ctx, conn, map[string]VoteSite{site.Service: site})
		}
	}()
	var prior string
	for range 2 {
		challenge := sendV2Vote(t, listener.Addr().String(), site, now)
		if prior == challenge {
			t.Fatal("Votifier reused its challenge")
		}
		prior = challenge
	}
	<-done
	drain(t, service)
	if len(grant) != 1 {
		t.Fatalf("re-signing one timestamp earned %d rewards", len(grant))
	}
}

func TestVotifierIdleConnectionsLeaveRoomForAnotherSource(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	require.NoError(t, err)
	t.Cleanup(func() { _ = listener.Close() })
	now := time.Now()
	s := testService(t, NewMemoryStore(), DefaultConfig(), Dependencies{}, &now)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- s.serveVotifier(ctx, &votePeerListener{Listener: listener}) }()
	var held []net.Conn
	for i := range 65 {
		conn, err := net.DialTimeout("tcp", listener.Addr().String(), time.Second)
		require.NoError(t, err)
		t.Cleanup(func() { _ = conn.Close() })
		require.NoError(t, conn.SetReadDeadline(time.Now().Add(time.Second)))
		greeting, err := bufio.NewReader(conn).ReadString('\n')
		switch {
		case i < 4, i == 64:
			require.NoError(t, err)
			require.True(t, strings.HasPrefix(greeting, "VOTIFIER 2 "))
			held = append(held, conn)
		default:
			require.Error(t, err)
			require.Empty(t, greeting)
			var networkErr net.Error
			if errors.As(err, &networkErr) {
				require.False(t, networkErr.Timeout(), "excess peers must be closed immediately")
			}
		}
	}
	for _, conn := range held {
		require.NoError(t, conn.SetReadDeadline(time.Now().Add(3*time.Second)))
		_, err := conn.Read(make([]byte, 1))
		require.ErrorIs(t, err, io.EOF)
	}
	cancel()
	require.NoError(t, <-done)
}

type votePeerListener struct {
	net.Listener
	accepted int
}

func (l *votePeerListener) Accept() (net.Conn, error) {
	conn, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	l.accepted++
	if l.accepted == 65 {
		return votePeerConn{Conn: conn}, nil
	}
	return conn, nil
}

type votePeerConn struct{ net.Conn }

func (c votePeerConn) RemoteAddr() net.Addr {
	return net.TCPAddrFromAddrPort(netip.MustParseAddrPort("192.0.2.2:1234"))
}

func sendV2Vote(t *testing.T, address string, site VoteSite, at time.Time) string {
	t.Helper()
	conn, err := net.DialTimeout("tcp", address, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	reader := bufio.NewReader(conn)
	greeting, err := reader.ReadString('\n')
	fields := strings.Fields(greeting)
	if err != nil || len(fields) != 3 || fields[0] != "VOTIFIER" || fields[1] != "2" {
		t.Fatalf("greeting %q: %v", greeting, err)
	}
	challenge := fields[2]
	payload, err := json.Marshal(map[string]any{"serviceName": site.Service, "username": "SamplePlayer",
		"uuid": firstPlayer, "address": "192.0.2.1", "timestamp": at.Unix(), "challenge": challenge})
	if err != nil {
		t.Fatal(err)
	}
	mac := hmac.New(sha256.New, site.token)
	mac.Write(payload)
	message, err := json.Marshal(map[string]string{"payload": string(payload), "signature": base64.StdEncoding.EncodeToString(mac.Sum(nil))})
	if err != nil {
		t.Fatal(err)
	}
	packet := binary.BigEndian.AppendUint16(nil, v2Magic)
	packet = binary.BigEndian.AppendUint16(packet, uint16(len(message)))
	packet = append(packet, message...)
	if _, err := conn.Write(packet); err != nil {
		t.Fatal(err)
	}
	response, err := reader.ReadString('\n')
	if err != nil || strings.TrimSpace(response) != `{"status":"ok"}` {
		t.Fatalf("acceptance %q: %v", response, err)
	}
	return challenge
}
