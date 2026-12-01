// Command moderation-token signs a time-limited staff credential.
package main

import (
	"flag"
	"fmt"
	"os"
	"time"

	"github.com/InfinityZ25/nexus/services/internal/moderation"
	"github.com/InfinityZ25/nexus/services/internal/platform"
)

func main() {
	keyFile := flag.String("private-key-file", "", "control-plane Ed25519 private key file")
	name := flag.String("name", "", "staff name or proxy/<proxy-id> for delegated credentials")
	ttl := flag.Duration("ttl", 24*time.Hour, "credential lifetime")
	flag.Parse()
	if err := printToken(*keyFile, *name, *ttl); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func printToken(keyFile, name string, ttl time.Duration) error {
	if keyFile == "" || name == "" || ttl < time.Second {
		return fmt.Errorf("provide -private-key-file, -name, and a lifetime of at least one second")
	}
	raw, err := os.ReadFile(keyFile)
	if err != nil {
		return fmt.Errorf("read signing key: %w", err)
	}
	key, err := platform.ParseEd25519Private(raw)
	if err != nil {
		return err
	}
	now := time.Now()
	token, err := moderation.SignModeratorToken(key, name, now, now.Add(ttl))
	if err != nil {
		return err
	}
	_, err = fmt.Fprintln(os.Stdout, token)
	return err
}
