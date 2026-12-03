package growth

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"regexp"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed economy_events.sql
var economyEvents string

// BindEconomy records durable events in the same transactions as economy's
// confirmed purchases, refund changes and started checkouts. Call it after
// the economy schema has been migrated.
func (s *PostgresStore) BindEconomy(ctx context.Context) error {
	return changeEconomyCapture(ctx, s.pool, economyEvents)
}

// UnbindEconomy stops writing new economy events when growth is disabled.
func UnbindEconomy(ctx context.Context, pool *pgxpool.Pool) error {
	return changeEconomyCapture(ctx, pool, `
		DROP TRIGGER IF EXISTS growth_purchase_event ON economy_purchases;
		DROP TRIGGER IF EXISTS growth_checkout_event ON economy_operations;`)
}

func changeEconomyCapture(ctx context.Context, pool *pgxpool.Pool, query string) error {
	return pgx.BeginFunc(ctx, pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(743018003)"); err != nil {
			return err
		}
		_, err := tx.Exec(ctx, query)
		return err
	})
}

var currencyCode = regexp.MustCompile(`^[a-z]{3}$`)

func (s *Service) observeEconomy(ctx context.Context, fact event) error {
	return s.recordEconomy(ctx, fact, "")
}

type purchaseShoutout struct {
	Product     string
	PurchasedAt time.Time
}

func (s *Service) recordEconomy(ctx context.Context, fact event, delivery string) error {
	if playerID(fact.Player) != fact.Player || fact.At.IsZero() || len(fact.ID) > 160 ||
		(fact.Kind != "checkout" && fact.Kind != "purchase" && fact.Kind != "refund") ||
		fact.Currency != "" && !currencyCode.MatchString(fact.Currency) {
		return errors.New("invalid economy event")
	}
	return s.db.update(ctx, "discord", func(tx transaction) error {
		if delivery != "" {
			if pending, err := tx.pending(delivery); err != nil || !pending {
				return err
			}
		}
		recorded, err := tx.recordOnce(fact)
		if err != nil || !recorded {
			return err
		}
		if fact.Kind != "purchase" || fact.Currency == "" || s.discord.webhook == "" || !label.MatchString(fact.Product) {
			return nil
		}
		key := "shoutout:" + fact.ID
		prefs, err := read[discordPreferences](tx, "discord-player:"+fact.Player)
		if err != nil || !prefs.Shoutouts || prefs.ShoutoutsSince.After(fact.At) {
			return err
		}
		return enqueue(tx, "shoutout", key, fact.Player, purchaseShoutout{Product: fact.Product, PurchasedAt: fact.At}, s.now())
	})
}

func (s *Service) shoutout(ctx context.Context, j job) error {
	// Older jobs carried only a product ID, so their consent period cannot be verified.
	if len(j.Payload) > 0 && j.Payload[0] == '"' {
		return nil
	}
	var purchase purchaseShoutout
	if err := json.Unmarshal(j.Payload, &purchase); err != nil {
		return err
	}
	if s.deps.Profile == nil {
		return nil
	}
	profile, err := s.deps.Profile(ctx, j.Player)
	if err != nil || !namePattern.MatchString(profile.GetName()) {
		return err
	}
	var prefs discordPreferences
	err = s.db.update(ctx, "discord", func(tx transaction) error {
		var err error
		prefs, err = read[discordPreferences](tx, "discord-player:"+j.Player)
		return err
	})
	if err != nil || !prefs.Shoutouts || prefs.ShoutoutsSince.After(purchase.PurchasedAt) {
		return err
	}
	return s.discord.announce(ctx, announcement{
		Title:       "Thanks for supporting Nexus!",
		Description: "`" + profile.GetName() + "` purchased `" + purchase.Product + "`.",
	})
}
