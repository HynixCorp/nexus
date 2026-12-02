package growth

import (
	"bytes"
	"crypto/rand"
	"crypto/rsa"
	"encoding/binary"
	"encoding/json"
	"net/netip"
	"testing"
	"time"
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
	ciphertext, err := rsa.EncryptPKCS1v15(rand.Reader, &key.PublicKey, []byte("VOTE\nExample\nNotch\n192.0.2.17\n1796198400\n"))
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
