package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"

	"github.com/nats-io/nkeys"
)

// generateNATSKeys writes the two seeds for per-server NATS credentials into a
// new private directory and prints the matching public keys as chart values.
// The seeds go into the control plane's Secret; the broker only needs the
// public keys. It refuses an existing directory so seeds are never replaced.
func generateNATSKeys(args []string, out io.Writer) error {
	if len(args) != 1 {
		return errors.New("usage: controlplane nats-keys <new-private-directory>")
	}
	if err := os.Mkdir(args[0], 0700); err != nil {
		return err
	}
	for _, key := range []struct {
		file, setting string
		generate      func() (nkeys.KeyPair, error)
	}{
		{"account.seed", "nats.perServer.issuer", nkeys.CreateAccount},
		{"curve.seed", "nats.perServer.xkey", nkeys.CreateCurveKeys},
	} {
		public, err := writeSeed(filepath.Join(args[0], key.file), key.generate)
		if err != nil {
			return err
		}
		if _, err := fmt.Fprintf(out, "%s=%s\n", key.setting, public); err != nil {
			return err
		}
	}
	return nil
}

func writeSeed(path string, generate func() (nkeys.KeyPair, error)) (string, error) {
	pair, err := generate()
	if err != nil {
		return "", err
	}
	defer pair.Wipe()
	seed, err := pair.Seed()
	if err != nil {
		return "", err
	}
	defer clear(seed)
	if err := os.WriteFile(path, seed, 0600); err != nil {
		return "", err
	}
	return pair.PublicKey()
}
