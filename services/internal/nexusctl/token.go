package nexusctl

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
	"unicode"
)

type claims struct {
	Subject   string `json:"sub"`
	Role      string `json:"role"`
	IssuedAt  int64  `json:"iat"`
	ExpiresAt int64  `json:"exp"`
}

func runMint(c command, args []string, opts *options, out io.Writer) error {
	keyPath := c.flags.String("key", "", "Ed25519 PKCS#8 PEM private key file (required)")
	role := c.flags.String("role", "", "admin, proxy, or server (required)")
	id := c.flags.String("id", "", "subject name or ID (required)")
	ttl := c.flags.Duration("ttl", time.Hour, "token lifetime")
	if err := parse(c, args, 0); err != nil {
		return err
	}
	if err := validateOutput(opts.output); err != nil {
		return err
	}
	if *keyPath == "" {
		return errors.New("-key is required")
	}
	data, err := os.ReadFile(*keyPath)
	if err != nil {
		return err
	}
	token, err := mint(data, *role, *id, *ttl, time.Now())
	if err != nil {
		return err
	}
	if opts.output == "json" {
		return json.NewEncoder(out).Encode(struct {
			Token string `json:"token"`
		}{Token: token})
	}
	_, err = fmt.Fprintln(out, token)
	return err
}

func mint(keyPEM []byte, role, id string, ttl time.Duration, now time.Time) (string, error) {
	switch role {
	case "admin", "proxy", "server":
	default:
		return "", errors.New("-role must be admin, proxy, or server")
	}
	if id == "" || strings.ContainsRune(id, ':') || strings.ContainsFunc(id, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}) {
		return "", errors.New("-id must be nonempty and contain no spaces, control characters, or colons")
	}
	if ttl < time.Second {
		return "", errors.New("-ttl must be at least one second")
	}

	block, rest := pem.Decode(keyPEM)
	if block == nil || block.Type != "PRIVATE KEY" || len(strings.TrimSpace(string(rest))) > 0 {
		return "", errors.New("expected one PKCS#8 PEM private key")
	}
	parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return "", fmt.Errorf("parse PKCS#8 private key: %w", err)
	}
	key, ok := parsed.(ed25519.PrivateKey)
	if !ok {
		return "", errors.New("private key is not Ed25519")
	}

	body, err := json.Marshal(claims{role + ":" + id, role, now.Unix(), now.Add(ttl).Unix()})
	if err != nil {
		return "", err
	}
	encode := base64.RawURLEncoding.EncodeToString
	message := encode([]byte(`{"alg":"EdDSA","typ":"JWT"}`)) + "." + encode(body)
	return message + "." + encode(ed25519.Sign(key, []byte(message))), nil
}
