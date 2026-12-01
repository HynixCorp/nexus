package main

import (
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"time"

	"github.com/InfinityZ25/nexus/services/internal/billing"
	cp "github.com/InfinityZ25/nexus/services/internal/controlplane"
	"github.com/InfinityZ25/nexus/services/internal/moderation"
	"github.com/InfinityZ25/nexus/services/internal/webauth"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/errgroup"
)

type extensions struct {
	moderation      moderation.Store
	auth            *webauth.Service
	billing         *billing.Service
	pruneChallenges func(context.Context, time.Time) error
	webKey          ed25519.PrivateKey
}

func configureExtensions(ctx context.Context, pool *pgxpool.Pool, service *cp.Service, key ed25519.PublicKey, log *slog.Logger) (extensions, error) {
	var ext extensions
	if pool == nil {
		ext.moderation = moderation.NewMemoryStore()
	} else {
		store, err := moderation.NewPostgresStore(ctx, pool)
		if err != nil {
			return ext, err
		}
		ext.moderation = store
	}
	origin := os.Getenv("NEXUS_WEB_ORIGIN")
	stripe, err := billing.StripeConfigFromEnv(origin)
	if err != nil {
		return ext, fmt.Errorf("parse NEXUS_STRIPE_ENABLED: %w", err)
	}
	if origin == "" {
		if stripe.Enabled {
			return ext, errors.New("Stripe billing requires NEXUS_WEB_ORIGIN")
		}
		return ext, nil
	}
	webKey, err := loadSigningKey(os.Getenv("NEXUS_WEB_JWT_PRIVATE_KEY_FILE"))
	if err != nil {
		return ext, fmt.Errorf("load NEXUS_WEB_JWT_PRIVATE_KEY_FILE: %w", err)
	}
	configured := false
	defer func() {
		if !configured {
			clear(webKey)
		}
	}()
	if webKey.Public().(ed25519.PublicKey).Equal(key) {
		return ext, errors.New("web auth requires a separate Ed25519 signing key")
	}
	var challenges webauth.ChallengeStore = webauth.NewMemoryStore()
	if pool != nil {
		store, err := webauth.NewPostgresStore(ctx, pool)
		if err != nil {
			return ext, err
		}
		challenges, ext.pruneChallenges = store, store.Prune
	}
	auth := webauth.ConfigFromEnv(webKey, key, challenges)
	auth.ValidateLinkIssuer = service.IsCurrentWebLinkIssuer
	ext.auth, err = webauth.New(auth)
	if err != nil {
		return ext, err
	}
	var payments billing.Payments
	if stripe.Enabled {
		if pool == nil {
			return ext, errors.New("Stripe billing requires the PostgreSQL store")
		}
		store, err := billing.NewPostgresStore(ctx, pool, cp.WriteBillingPlan)
		if err != nil {
			return ext, err
		}
		stripe.Logger = log
		payments, err = billing.NewStripe(stripe, store)
		if err != nil {
			return ext, err
		}
	}
	ext.billing = billing.NewService(payments)
	ext.webKey = webKey
	configured = true
	service.EnableBrowserAuth()
	return ext, nil
}

func (ext extensions) handler(service *cp.Service, key ed25519.PublicKey, synced func() bool, log *slog.Logger) http.Handler {
	mux := http.NewServeMux()
	mux.Handle("/", service.Handler(key, synced))
	path, handler := moderation.NewHandler(ext.moderation, key, log, service)
	mux.Handle(path, service.GuardModerationRPC(key, handler))
	if ext.auth == nil {
		return mux
	}
	mux.Handle(ext.auth.Handler())
	mux.Handle(ext.billing.Handler())
	mux.Handle("/webhooks/stripe", ext.billing.Webhook())
	return ext.auth.Middleware(mux)
}

func (ext extensions) start(ctx context.Context, group *errgroup.Group, bus *cp.NATSBus, log *slog.Logger) {
	group.Go(func() error { return moderation.RunEvents(ctx, ext.moderation, bus, log) })
	if ext.pruneChallenges == nil {
		return
	}
	group.Go(func() error {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for ctx.Err() == nil {
			attempt, cancel := context.WithTimeout(ctx, 5*time.Second)
			err := ext.pruneChallenges(attempt, time.Now())
			cancel()
			if err != nil && ctx.Err() == nil {
				log.WarnContext(ctx, "web auth challenge pruning will retry", "error", err)
			}
			select {
			case <-ctx.Done():
				return nil
			case <-ticker.C:
			}
		}
		return nil
	})
}
