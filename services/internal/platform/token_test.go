package platform

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"strings"
	"testing"
	"time"
)

func TestEd25519KeyAndTokenValidation(t *testing.T) {
	t.Parallel()
	public, private, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	pkcs8, err := x509.MarshalPKCS8PrivateKey(private)
	if err != nil {
		t.Fatal(err)
	}
	for _, input := range [][]byte{
		pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8}),
		[]byte(base64.StdEncoding.EncodeToString(private.Seed())),
		[]byte(base64.RawURLEncoding.EncodeToString(private)),
	} {
		key, err := ParseEd25519Private(input)
		if err != nil || !key.Equal(private) {
			t.Fatalf("parse private key: %v", err)
		}
	}
	now := time.Now()
	expected := Claims{Subject: "server:lobby", Role: "lobby", ExpiresAt: now.Add(time.Minute).Unix()}
	token, err := SignToken(private, expected)
	if err != nil {
		t.Fatal(err)
	}
	claims, err := VerifyToken(public, token, now)
	if err != nil || claims != expected {
		t.Fatalf("claims %+v, %v", claims, err)
	}
	if _, err := VerifyToken(public, token, now.Add(time.Minute)); err == nil {
		t.Fatal("accepted expired token")
	}
	fields := strings.Split(token, ".")
	fields[1] = base64.RawURLEncoding.EncodeToString([]byte(`{"sub":"admin:root","role":"admin"}`))
	if _, err := VerifyToken(public, strings.Join(fields, "."), now); err == nil {
		t.Fatal("accepted a modified token")
	}
	if _, err := SignToken(private, Claims{Subject: "server:games", Role: "admin"}); err == nil {
		t.Fatal("accepted a subject with the wrong role")
	}
	// A revocation generation only means something for a token bound to one server.
	bound := Claims{Subject: "server:world", Role: "server", ServerUID: "uid", Generation: 3, ExpiresAt: now.Add(time.Minute).Unix()}
	token, err = SignToken(private, bound)
	if err != nil {
		t.Fatal(err)
	}
	if claims, err := VerifyToken(public, token, now); err != nil || claims != bound {
		t.Fatalf("bound claims %+v, %v", claims, err)
	}
	for _, invalid := range []Claims{
		{Subject: "server:world", Role: "server", Generation: 1},
		{Subject: "server:world", Role: "server", ServerUID: "uid", Generation: -1},
	} {
		if _, err := SignToken(private, invalid); err == nil {
			t.Fatalf("accepted generation claims %+v", invalid)
		}
	}
}
