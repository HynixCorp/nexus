package nexusctl

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
	"unicode"

	"github.com/InfinityZ25/nexus/services/internal/platform"
)

func runMint(c command, args []string, opts *options, out io.Writer) error {
	keyPath := c.flags.String("key", "", "Ed25519 private key file (PKCS#8 PEM or base64, required)")
	role := c.flags.String("role", "", "admin, proxy, server, or lobby (required)")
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
	defer clear(data)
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

func mint(keyData []byte, role, id string, ttl time.Duration, now time.Time) (string, error) {
	switch role {
	case "admin", "proxy", "server", "lobby":
	default:
		return "", errors.New("-role must be admin, proxy, server, or lobby")
	}
	if id == "" || strings.ContainsRune(id, ':') || strings.ContainsFunc(id, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}) {
		return "", errors.New("-id must be nonempty and contain no spaces, control characters, or colons")
	}
	if ttl < time.Second {
		return "", errors.New("-ttl must be at least one second")
	}

	key, err := platform.ParseEd25519Private(keyData)
	if err != nil {
		return "", fmt.Errorf("read signing key: %w", err)
	}
	defer clear(key)
	subjectRole := role
	if role == "lobby" {
		subjectRole = "server"
	}
	return platform.SignToken(key, platform.Claims{
		Subject: subjectRole + ":" + id, Role: role, IssuedAt: now.Unix(), ExpiresAt: now.Add(ttl).Unix(),
	})
}

func runKeygen(c command, args []string) error {
	path := c.flags.String("out", "", "new private key file (required)")
	if err := parse(c, args, 0); err != nil {
		return err
	}
	if *path == "" {
		return errors.New("-out is required")
	}
	_, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	defer clear(key)
	data, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return err
	}
	defer clear(data)
	file, err := os.OpenFile(*path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	err = pem.Encode(file, &pem.Block{Type: "PRIVATE KEY", Bytes: data})
	err = errors.Join(err, file.Close())
	if err != nil {
		return errors.Join(err, os.Remove(*path))
	}
	return nil
}
