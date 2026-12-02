package nexusctl

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"

	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/jackc/pgx/v5/pgxpool"
)

func runVerifyLedger(ctx context.Context, c command, args []string, opts *options, out io.Writer) error {
	if err := parse(c, args, 0); err != nil {
		return err
	}
	if err := validateOutput(opts.output); err != nil {
		return err
	}
	if opts.timeout <= 0 {
		return errors.New("-timeout must be positive")
	}
	url := os.Getenv("NEXUS_DATABASE_URL")
	if url == "" {
		return errors.New("set NEXUS_DATABASE_URL to the database to verify")
	}
	ctx, cancel := context.WithTimeout(ctx, opts.timeout)
	defer cancel()
	pool, err := pgxpool.New(ctx, url)
	if err != nil {
		return errors.New("invalid NEXUS_DATABASE_URL")
	}
	defer pool.Close()
	if err := economy.VerifyLedger(ctx, pool); err != nil {
		return err
	}
	if opts.output == "json" {
		_, err = fmt.Fprintln(out, `{"verified":true}`)
	} else {
		_, err = fmt.Fprintln(out, "Economy ledger verified")
	}
	return err
}
