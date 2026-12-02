package nexusctl

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"
	"time"

	"github.com/HynixCorp/nexus/services/internal/billing"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"sigs.k8s.io/yaml"
)

func runStripeBootstrap(ctx context.Context, args []string, timeout time.Duration, stdout, stderr io.Writer) error {
	const name = "economy stripe bootstrap"
	flags := flag.NewFlagSet(name, flag.ContinueOnError)
	flags.SetOutput(stderr)
	flags.Usage = func() {
		fmt.Fprintf(stderr, "Usage: nexusctl %s [options]\n", name)
		flags.PrintDefaults()
	}
	catalogPath := flags.String("catalog", os.Getenv("NEXUS_ECONOMY_CONFIG"), "economy catalog YAML (defaults to the bundled catalog)")
	secretFile := flags.String("secret-key-file", "", "read the Stripe key from this file instead of NEXUS_STRIPE_SECRET_KEY")
	dryRun := flags.Bool("dry-run", false, "print planned offers without credentials or Stripe requests")
	flags.DurationVar(&timeout, "timeout", timeout, "total Stripe bootstrap timeout")
	if err := parse(command{flags: flags, name: name}, args, 0); err != nil {
		return err
	}
	config, err := economy.LoadConfig(*catalogPath)
	if err != nil {
		return fmt.Errorf("load economy catalog: %w", err)
	}
	if *dryRun {
		for _, offer := range config.CashOffers() {
			cadence := "one-time"
			if offer.Monthly {
				cadence = "monthly"
			}
			if _, err := fmt.Fprintf(stdout, "%s\t%s\t%s %d minor units\t%s\n",
				offer.ID, offer.Name, strings.ToUpper(offer.Currency), offer.AmountMinor, cadence); err != nil {
				return err
			}
		}
		return nil
	}
	if timeout <= 0 {
		return errors.New("-timeout must be positive")
	}
	key := os.Getenv("NEXUS_STRIPE_SECRET_KEY")
	if *secretFile != "" {
		raw, err := os.ReadFile(*secretFile)
		if err != nil {
			return fmt.Errorf("read Stripe key file: %w", err)
		}
		key = string(raw)
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	prices, err := billing.BootstrapEconomyStripe(ctx, config, strings.TrimSpace(key), "")
	if err != nil {
		return err
	}
	output, err := yaml.Marshal(map[string]map[string]string{"stripePrices": prices})
	if err != nil {
		return err
	}
	_, err = stdout.Write(output)
	return err
}
