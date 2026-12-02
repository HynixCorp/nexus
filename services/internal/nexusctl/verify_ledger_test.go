package nexusctl

import (
	"bytes"
	"context"
	"io"
	"net/url"
	"os"
	"testing"

	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
)

func TestLedgerVerificationCommand(t *testing.T) {
	t.Setenv("NEXUS_TOKEN", "")
	t.Setenv("NEXUS_DATABASE_URL", "")
	verify := func(out io.Writer) error {
		return Run(t.Context(), []string{"economy", "verify-ledger", "-o", "json"}, out, io.Discard)
	}
	require.ErrorContains(t, verify(io.Discard), "NEXUS_DATABASE_URL")
	raw := os.Getenv("NEXUS_TEST_POSTGRES_URL")
	if raw == "" {
		t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
	}
	dsn, err := url.Parse(raw)
	require.NoError(t, err)
	admin, err := pgxpool.New(t.Context(), raw)
	require.NoError(t, err)
	defer admin.Close()
	schema := "verify_" + uuid.NewString()[:8]
	_, err = admin.Exec(t.Context(), "CREATE SCHEMA "+schema)
	require.NoError(t, err)
	defer admin.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
	query := dsn.Query()
	query.Set("search_path", schema)
	dsn.RawQuery = query.Encode()
	t.Setenv("NEXUS_DATABASE_URL", dsn.String())
	pool, err := pgxpool.New(t.Context(), dsn.String())
	require.NoError(t, err)
	defer pool.Close()
	require.ErrorContains(t, verify(io.Discard), "economy_journal") // No migration on a blank restore.
	_, err = economy.NewPostgresStore(t.Context(), pool)
	require.NoError(t, err)
	var out bytes.Buffer
	require.NoError(t, verify(&out))
	require.JSONEq(t, `{"verified":true}`, out.String())
	_, err = pool.Exec(t.Context(), "INSERT INTO economy_accounts (player_uuid,coins) VALUES ($1,1)", uuid.New())
	require.NoError(t, err)
	require.ErrorContains(t, verify(io.Discard), "1 wallet(s)")
}
