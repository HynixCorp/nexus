package nexusctl

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestStripeBootstrapDryRun(t *testing.T) {
	t.Setenv("NEXUS_TOKEN", "")
	t.Setenv("NEXUS_STRIPE_SECRET_KEY", "")
	t.Setenv("NEXUS_ECONOMY_CONFIG", "")
	var stdout, stderr bytes.Buffer
	require.NoError(t, Run(t.Context(), []string{
		"economy", "stripe", "bootstrap", "--dry-run", "--secret-key-file", filepath.Join(t.TempDir(), "missing"),
	}, &stdout, &stderr))
	require.Empty(t, stderr.String())
	lines := strings.Split(strings.TrimSpace(stdout.String()), "\n")
	require.Len(t, lines, 8)
	require.Contains(t, lines, "lantern-monthly\tLantern Monthly\tUSD 399 minor units\tmonthly")
	require.Contains(t, lines, "beacon-lifetime\tBeacon Lifetime\tUSD 7499 minor units\tone-time")
	require.Contains(t, lines, "season-1-premium\tSeason 1 Premium Pass\tUSD 799 minor units\tone-time")
}

func TestStripeBootstrapDoesNotExposeKey(t *testing.T) {
	t.Setenv("NEXUS_ECONOMY_CONFIG", "")
	t.Setenv("NEXUS_STRIPE_SECRET_KEY", "fake-invalid-environment-value")
	var stdout, stderr bytes.Buffer
	args := []string{"economy", "stripe", "bootstrap"}
	err := Run(t.Context(), args, &stdout, &stderr)
	require.EqualError(t, err, "a Stripe test or live secret key is required")

	// A key file overrides the environment. Its contents are withheld on errors.
	file := filepath.Join(t.TempDir(), "key")
	require.NoError(t, os.WriteFile(file, []byte("fake-invalid-file-value\n"), 0600))
	err = Run(t.Context(), append(args, "--secret-key-file", file), &stdout, &stderr)
	require.EqualError(t, err, "a Stripe test or live secret key is required")
	require.Empty(t, stdout.String())
	require.Empty(t, stderr.String())
}
