package main

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"sync"
	"time"

	"github.com/HynixCorp/nexus/services/internal/agent"
	"github.com/HynixCorp/nexus/services/internal/billing"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/growth"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/HynixCorp/nexus/services/internal/preferences"
	"github.com/HynixCorp/nexus/services/internal/social"
	"github.com/HynixCorp/nexus/services/internal/tournaments"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/nats-io/nats.go"
	"golang.org/x/sync/errgroup"
)

type extensions struct {
	backlogPool     *pgxpool.Pool
	service         *cp.Service
	moderation      moderation.Store
	preferences     preferences.Store
	progression     *progressionExtension
	economy         *economy.Service
	growth          *growth.Service
	tournaments     *tournaments.Service
	social          *social.Service
	auth            *webauth.Service
	billing         *billing.Service
	pruneChallenges func(context.Context, time.Time) error
	webKey          ed25519.PrivateKey
	// moderationOptions configures the moderation handler, such as the helper mute limit.
	moderationOptions []moderation.Option
	staffHelperMute   time.Duration
}

func configureExtensions(ctx context.Context, pool *pgxpool.Pool, service *cp.Service, key ed25519.PublicKey, log *slog.Logger) (extensions, error) {
	ext := extensions{service: service, backlogPool: pool}
	regions, err := cp.ParsePlacementCatalog(os.Getenv("NEXUS_REGION_PLANS"))
	if err != nil {
		return ext, fmt.Errorf("parse NEXUS_REGION_PLANS: %w", err)
	}
	service.UsePlacementCatalog(regions)
	service.UseSnapshotCleanup(snapshotCleanup(log))
	helperMute, err := helperMuteLimit(os.Getenv("NEXUS_MODERATION_HELPER_MAX_MUTE"))
	if err != nil {
		return ext, err
	}
	ext.staffHelperMute = helperMute
	ext.moderationOptions = append(ext.moderationOptions, moderation.WithHelperMuteLimit(helperMute))
	if pool == nil {
		ext.moderation = moderation.NewMemoryStore()
	} else {
		store, err := moderation.NewPostgresStore(ctx, pool)
		if err != nil {
			return ext, err
		}
		ext.moderation = store
	}
	ext.economy, err = configureEconomy(ctx, pool)
	if err != nil {
		return ext, err
	}
	if ext.economy != nil {
		service.UseSupporterEntitlements(ext.economy.ActiveSupporters)
	}
	if pool == nil {
		ext.preferences = preferences.NewMemoryStore()
	} else if ext.preferences, err = preferences.NewPostgresStore(ctx, pool); err != nil {
		return ext, err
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
	auth.Logger = log
	auth.ValidateLinkIssuer = service.IsCurrentWebLinkIssuer
	auth.PlayerOnLobby = service.PlayerOnWorkload
	ext.auth, err = webauth.New(auth)
	if err != nil {
		return ext, err
	}
	var payments billing.Payments
	if stripe.Enabled {
		if pool == nil {
			return ext, errors.New("Stripe billing requires the PostgreSQL store")
		}
		store, err := billing.NewPostgresStore(ctx, pool, service.WriteBillingPlan)
		if err != nil {
			return ext, err
		}
		stripe.Logger = log
		stripe.Economy = ext.economy
		payments, err = billing.NewStripe(stripe, store)
		if err != nil {
			return ext, err
		}
	}
	if checkout, ok := payments.(economy.CheckoutProvider); ok {
		ext.economy.UseCheckout(checkout)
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
	path, handler := moderation.NewHandler(ext.moderation, key, log, service, ext.moderationOptions...)
	mux.Handle(path, handler)
	if ext.economy != nil {
		mux.Handle(ext.economy.Handler(key, service, log, service.PlayerRoleIDs))
	}
	if ext.preferences != nil {
		var extra preferences.ExtraLayouts
		if ext.economy != nil {
			extra = ext.economy.ExtraSavedKitLayouts
		}
		mux.Handle(preferences.Handler(ext.preferences, key, service, extra, log))
	}
	if ext.social != nil {
		mux.Handle(ext.social.Handler(key))
	}
	if ext.growth != nil {
		mux.Handle(ext.growth.Handler(key))
	}
	if ext.progression != nil {
		mux.Handle(ext.progression.Handler(key, service, ext.progression.gameServerReads, log))
	}
	if ext.tournaments != nil {
		mux.Handle(ext.tournaments.Handler(key, log))
	}
	if ext.auth == nil {
		return mux
	}
	mux.Handle(ext.staffHandler())
	mux.Handle(ext.auth.Handler())
	mux.Handle(ext.billing.Handler())
	mux.Handle("/webhooks/stripe", ext.billing.Webhook())
	return ext.auth.Middleware(mux)
}

func (ext extensions) start(ctx context.Context, group *errgroup.Group, bus *cp.NATSBus, conn *nats.Conn, key ed25519.PublicKey, log *slog.Logger) {
	group.Go(func() error { return runBacklogMetrics(ctx, conn, ext.backlogPool, log) })
	if ext.economy != nil {
		group.Go(func() error {
			return matchresult.Run(ctx, conn, key, "nexus-controlplane-economy", ext.economy.CreditMatch, log)
		})
		group.Go(func() error {
			return sessionresult.Run(ctx, conn, key, "nexus-economy-sessions", ext.economy.CreditSession, log)
		})
		group.Go(func() error { return ext.economy.RunMaintenance(ctx, bus, log) })
	}
	if ext.social != nil {
		group.Go(func() error { return ext.social.Run(ctx, bus, conn, key) })
	}
	if ext.growth != nil {
		group.Go(func() error { return ext.growth.RunWorker(ctx) })
		group.Go(func() error { return ext.growth.RunPresence(ctx, conn) })
	}
	if ext.progression != nil {
		group.Go(func() error { return ext.progression.RunMatches(ctx, conn, key, log) })
		group.Go(func() error {
			return sessionresult.Run(ctx, conn, key, "nexus-progression-sessions", ext.progression.IngestSession, log)
		})
		group.Go(func() error { return ext.progression.RunOutbox(ctx, bus, log) })
		group.Go(func() error {
			return ext.progression.RunSessionPrune(ctx, func(err error) {
				log.WarnContext(ctx, "progression session pruning will retry", "error", err)
			})
		})
		group.Go(func() error {
			return ext.progression.RunRatingDecay(ctx, func(err error) {
				log.WarnContext(ctx, "progression rating decay will retry", "error", err)
			})
		})
	}
	if ext.tournaments != nil {
		group.Go(func() error {
			return matchresult.RunTournamentConsumer(ctx, conn, key, "nexus-controlplane-tournaments", ext.tournaments.ApplyVerified, log)
		})
		group.Go(func() error { return ext.tournaments.Run(ctx, log) })
	}
	group.Go(func() error { return moderation.RunEvents(ctx, ext.moderation, bus, log) })
	group.Go(func() error { return ext.service.RunSnapshotCleanup(ctx) })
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

// snapshotCleanup returns the object store new worlds are created in and the
// function that purges a deleted world's archives. The store comes from
// NEXUS_S3_ENDPOINT, NEXUS_S3_REGION and NEXUS_S3_BUCKET. The purge uses
// NEXUS_SNAPSHOT_CLEANUP_ACCESS_KEY_ID and NEXUS_SNAPSHOT_CLEANUP_SECRET_ACCESS_KEY
// when both are set, then the MinIO issuer's administrator, then the ambient
// AWS identity. That identity needs to list and delete object versions beneath
// servers/.
func snapshotCleanup(log *slog.Logger) (cp.SnapshotTarget, cp.SnapshotPurgeFunc) {
	target := cp.SnapshotTarget{
		Endpoint: os.Getenv("NEXUS_S3_ENDPOINT"), Bucket: os.Getenv("NEXUS_S3_BUCKET"),
		// The agent and the operator use the same default region.
		Region: cmp.Or(os.Getenv("NEXUS_S3_REGION"), "us-east-1"),
	}
	if target.Bucket == "" {
		if log != nil {
			log.Warn("NEXUS_S3_BUCKET is not set; deleted worlds stay queued for storage cleanup")
		}
		return target, nil
	}
	id, secret := os.Getenv("NEXUS_SNAPSHOT_CLEANUP_ACCESS_KEY_ID"), os.Getenv("NEXUS_SNAPSHOT_CLEANUP_SECRET_ACCESS_KEY")
	if (id == "" || secret == "") && os.Getenv("NEXUS_SNAPSHOT_ISSUER") == "minio" {
		// The MinIO issuer's administrator can already delete any object in the bucket.
		id, secret = os.Getenv("NEXUS_MINIO_ADMIN_ACCESS_KEY_ID"), os.Getenv("NEXUS_MINIO_ADMIN_SECRET_ACCESS_KEY")
	}
	var identity aws.CredentialsProvider
	if id != "" && secret != "" {
		identity = credentials.NewStaticCredentialsProvider(id, secret, "")
	}
	// A world records its store at creation, so a purge may address an earlier endpoint.
	type storeKey struct{ endpoint, region string }
	var mu sync.Mutex
	purgers := make(map[storeKey]func(context.Context, string, string) error)
	return target, func(ctx context.Context, world cp.SnapshotTarget, prefix string) error {
		key := storeKey{world.Endpoint, world.Region}
		mu.Lock()
		purge := purgers[key]
		mu.Unlock()
		if purge == nil {
			var err error
			if purge, err = agent.SnapshotPurger(ctx, world.Endpoint, world.Region, identity); err != nil {
				return err
			}
			mu.Lock()
			purgers[key] = purge
			mu.Unlock()
		}
		return purge(ctx, world.Bucket, prefix)
	}
}

// helperMuteLimit parses NEXUS_MODERATION_HELPER_MAX_MUTE, the longest
// temporary mute a helper may issue. Empty keeps the moderation default.
func helperMuteLimit(raw string) (time.Duration, error) {
	if raw == "" {
		return moderation.DefaultHelperMuteLimit, nil
	}
	limit, err := time.ParseDuration(raw)
	if err != nil || limit < time.Second {
		return 0, errors.New("NEXUS_MODERATION_HELPER_MAX_MUTE must be a duration of at least 1s, such as 24h")
	}
	return limit, nil
}
