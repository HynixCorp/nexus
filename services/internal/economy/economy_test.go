package economy

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	alice = "3aa31cc2-9964-45bd-a9b6-2931bdae9f81"
	bob   = "8ec4c0cb-1c88-435a-95bc-5eb72d76e9ae"
	carol = "9edd9420-d24f-4fef-86ba-e37553a0ceae"
)

func eachStore(t *testing.T, run func(*testing.T, Store)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if url == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		pool, err := pgxpool.New(t.Context(), url)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		schema := "economy_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = pool.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := pool.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			require.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(url)
		require.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		cfg.MaxConns = 4
		isolated, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require.NoError(t, err)
		t.Cleanup(isolated.Close)
		store, err := NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		_, err = NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		run(t, store)
	})
}

func fixture(t *testing.T, store Store) *Service {
	t.Helper()
	config, err := LoadConfig("")
	require.NoError(t, err)
	s := NewService(config, store)
	s.now = func() time.Time { return time.Date(2026, 12, 2, 12, 0, 0, 0, time.UTC) }
	return s
}

func balance(t *testing.T, store Store, player string, wantCoins, wantGems int64) {
	t.Helper()
	a, err := store.read(t.Context(), player)
	require.NoError(t, err)
	require.Equal(t, wantCoins, a.Coins)
	require.Equal(t, wantGems, a.Gems)
}

func TestDefaultCatalogMatchesCosmeticsAndHelm(t *testing.T) {
	cfg, err := LoadConfig("")
	require.NoError(t, err)
	raw, err := os.ReadFile("../../../features/cosmetics/src/main/resources/economy-products.json")
	require.NoError(t, err)
	var seeds []json.RawMessage
	require.NoError(t, json.Unmarshal(raw, &seeds))
	count := 0
	for _, p := range cfg.products {
		if p.Kind == cosmetic {
			count++
		}
	}
	require.Len(t, seeds, count)
	for _, seed := range seeds {
		p := new(v1.EconomyProduct)
		require.NoError(t, protojson.Unmarshal(seed, p))
		configured := cfg.byID[p.Id]
		require.NotNil(t, configured, p.Id)
		require.Equal(t, p.Slot, configured.Slot, p.Id)
	}
	helm, err := os.ReadFile("../../../deploy/helm/nexus/economy/default.yaml")
	require.NoError(t, err)
	require.Equal(t, string(defaultConfig), string(helm))
}

func TestSpendingAndLedger(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		grant := GrantRequest{PlayerUUID: alice, Source: "progression.quest", IdempotencyKey: "seed", Reason: "Test rewards", Coins: 150}
		require.NoError(t, s.Grant(ctx, grant))
		require.NoError(t, s.Grant(ctx, grant))
		conflict := grant
		conflict.Coins++
		require.ErrorIs(t, s.Grant(ctx, conflict), errConflict)

		requests := []virtualPurchase{
			{Payer: alice, Recipient: alice, Product: "ember-burst", Key: "purchase-a", Currency: coins},
			{Payer: alice, Recipient: bob, Product: "petal-pop", Key: "purchase-b", Currency: coins},
		}
		type result struct {
			request  virtualPurchase
			purchase *v1.EconomyPurchase
			err      error
		}
		results := make(chan result, len(requests))
		var wg sync.WaitGroup
		for _, req := range requests {
			wg.Go(func() {
				p, _, err := s.purchaseVirtual(ctx, req)
				results <- result{req, p, err}
			})
		}
		wg.Wait()
		close(results)
		failures := 0
		for out := range results {
			if out.err != nil {
				require.ErrorIs(t, out.err, errFunds)
				a, err := store.read(ctx, out.request.Recipient)
				require.NoError(t, err)
				require.NotContains(t, a.Items, out.request.Product)
				failures++
				continue
			}
			replayed, wallet, err := s.purchaseVirtual(ctx, out.request)
			require.NoError(t, err)
			require.True(t, proto.Equal(out.purchase, replayed))
			require.Zero(t, wallet.Coins)
		}
		require.Equal(t, 1, failures)
		balance(t, store, alice, 0, 0)
		audit := adminChange{Player: alice, Key: "overdraw", Reason: "Test too large adjustment", Currency: coins, Delta: -1}
		_, err := s.admin(ctx, audit)
		require.ErrorIs(t, err, errFunds)
		if pg, ok := store.(*PostgresStore); ok {
			var unbalanced int
			err := pg.pool.QueryRow(ctx, `SELECT count(*) FROM (
				SELECT id,currency FROM economy_postings GROUP BY id,currency HAVING SUM(amount) <> 0
			) unbalanced`).Scan(&unbalanced)
			require.NoError(t, err)
			require.Zero(t, unbalanced)
		}
	})
}

func TestGiftAndWardrobe(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		require.NoError(t, s.Grant(ctx, GrantRequest{PlayerUUID: alice, Source: "test", IdempotencyKey: "gr1", Reason: "Testing", Coins: 500}))
		gift := virtualPurchase{Payer: alice, Recipient: bob, Product: "petal-pop", Key: "gift", Currency: coins}
		p, w, err := s.purchaseVirtual(ctx, gift)
		require.NoError(t, err)
		require.Equal(t, bob, p.RecipientUuid)
		require.EqualValues(t, 350, w.Coins)
		_, _, err = s.purchaseVirtual(ctx, gift)
		require.NoError(t, err)
		gift.Recipient = carol
		_, _, err = s.purchaseVirtual(ctx, gift)
		require.ErrorIs(t, err, errConflict)
		balance(t, store, bob, 0, 0)

		item := s.config.byID["petal-pop"]
		item.Requirements = &v1.EconomyRequirements{SupporterRankId: "lantern"}
		_, err = s.equip(ctx, bob, item.Slot, item)
		require.ErrorIs(t, err, errRequirements)
		item.Requirements = nil
		loadout, err := s.equip(ctx, bob, item.Slot, item)
		require.NoError(t, err)
		require.Equal(t, item.Id, loadout.Equipped[item.Slot])
		_, err = s.admin(ctx, adminChange{Player: bob, Key: "revoke", Reason: "Testing", Item: item.Id, Revoke: true})
		require.NoError(t, err)
		a, err := store.read(ctx, bob)
		require.NoError(t, err)
		require.Empty(t, a.Equipped)
		require.Empty(t, a.Items)
		history, err := store.history(ctx, alice, "", 10)
		require.NoError(t, err)
		require.Len(t, history, 1)
	})
}

func TestMatchCreditsAndUTCDailyCap(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		s.config.DailyCoinCap = 50
		current := time.Date(2026, 12, 2, 23, 59, 0, 0, time.UTC)
		s.now = func() time.Time { return current }
		match := func(id string, game string, at time.Time) *v1.MatchResultEvent {
			return &v1.MatchResultEvent{
				ServerId: "game-1", At: timestamppb.New(at),
				Result: &v1.MatchResult{
					ResultId: id, GameType: game, DurationSeconds: 60,
					Participants: []*v1.PlayerRef{{Uuid: alice}, {Uuid: bob}, {Uuid: alice}},
					Winners:      []*v1.PlayerRef{{Uuid: alice}, {Uuid: carol}},
				},
			}
		}
		ctx := t.Context()
		m := match("result-1", "uhc", current)
		require.NoError(t, s.CreditMatch(ctx, m))
		m.Result.Participants = append(m.Result.Participants, &v1.PlayerRef{Uuid: carol})
		require.NoError(t, s.CreditMatch(ctx, m))
		require.NoError(t, s.CreditMatch(ctx, match("result-2", "skywars", current)))
		balance(t, store, alice, 50, 0)
		balance(t, store, bob, 30, 0)
		balance(t, store, carol, 0, 0)
		current = current.Add(2 * time.Minute)
		require.NoError(t, s.CreditMatch(ctx, match("result-3", "uhc", current.Add(-24*time.Hour))))
		require.NoError(t, s.CreditMatch(ctx, m))
		balance(t, store, alice, 85, 0)
		balance(t, store, bob, 45, 0)
		require.NoError(t, s.CreditMatch(ctx, match("result-4", "uhc", current.Add(-48*time.Hour))))
		balance(t, store, alice, 100, 0)
		balance(t, store, bob, 60, 0)
	})
}

type testCheckout struct{ order CheckoutOrder }

func (f *testCheckout) CheckoutEconomy(_ context.Context, order CheckoutOrder) (string, error) {
	f.order = order
	return "https://checkout.stripe.test/session", nil
}

func TestPaymentGrantsRefundsAndCreatorLedger(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		f := new(testCheckout)
		s.UseCheckout(f)
		s.config.Creators["spark"] = Creator{PlayerUUID: carol, BasisPoints: 1000}
		ctx := t.Context()
		require.NoError(t, store.transact(ctx, []string{alice}, func(tx transaction) error {
			tx.account(alice).CreatorCode = "spark"
			return nil
		}))

		pay := func(product, charge string) Payment {
			t.Helper()
			price := "price_" + strings.ReplaceAll(product, "-", "_")
			s.config.StripePrices[product] = price
			address, err := s.createCheckout(ctx, alice, product, product+"-order")
			require.NoError(t, err)
			require.Equal(t, "https://checkout.stripe.test/session", address)
			order := f.order
			return Payment{ID: charge, OrderID: order.ID, Player: alice, Product: product, StripePrice: price,
				Currency: order.Currency, Amount: order.AmountMinor, PaidAt: s.now()}
		}

		gemsPay := pay("gems-500", "pi_gems")
		require.Equal(t, "spark", f.order.CreatorCode)
		require.NoError(t, store.transact(ctx, []string{alice}, func(tx transaction) error {
			tx.account(alice).CreatorCode = ""
			return nil
		}))
		require.NoError(t, s.ReconcilePayment(ctx, gemsPay))
		require.NoError(t, s.ReconcilePayment(ctx, gemsPay))
		balance(t, store, alice, 0, 500)
		_, err := s.admin(ctx, adminChange{Player: alice, Key: "spent", Reason: "Testing", Currency: gems, Delta: -450})
		require.NoError(t, err)
		gemsPay.Refunded = 200
		require.NoError(t, s.ReconcilePayment(ctx, gemsPay))
		require.NoError(t, s.ReconcilePayment(ctx, gemsPay))
		a, err := store.read(ctx, alice)
		require.NoError(t, err)
		require.Zero(t, a.Gems)
		require.EqualValues(t, 150, a.GemDebt)

		report, err := store.payouts(ctx, s.now().Add(-time.Hour), s.now().Add(time.Hour), "")
		require.NoError(t, err)
		require.Len(t, report, 1)
		require.EqualValues(t, 499, report[0].GrossMinor)
		require.EqualValues(t, 200, report[0].RefundedMinor)
		require.EqualValues(t, 29, report[0].PayoutMinor)

		passPay := pay("season-1-premium", "pi_pass")
		require.NoError(t, s.ReconcilePayment(ctx, passPay))
		has, err := s.HasPremiumPass(ctx, alice, "season-1")
		require.NoError(t, err)
		require.True(t, has)
		passPay.Disputed = passPay.Amount
		require.NoError(t, s.ReconcilePayment(ctx, passPay))
		has, err = s.HasPremiumPass(ctx, alice, "season-1")
		require.NoError(t, err)
		require.False(t, has)
		passPay.Disputed = 0
		require.NoError(t, s.ReconcilePayment(ctx, passPay))
		has, err = s.HasPremiumPass(ctx, alice, "season-1")
		require.NoError(t, err)
		require.True(t, has)

		rankPay := pay("beacon-monthly", "in_sub_first")
		rankPay.SubscriptionID = "sub_beacon"
		rankPay.PeriodStart = s.now()
		rankPay.PeriodEnd = s.now().AddDate(0, 1, 0)
		require.NoError(t, s.ReconcilePayment(ctx, rankPay))
		require.NoError(t, s.ReconcilePayment(ctx, rankPay))
		a, err = store.read(ctx, alice)
		require.NoError(t, err)
		require.Zero(t, a.GemDebt)
		require.EqualValues(t, 100, a.Gems)
		require.Equal(t, "beacon", s.entitlements(alice, a, s.now()).Supporter.RankId)

		rankPay.SubscriptionEnded = true
		require.NoError(t, s.EndSubscription(ctx, alice, rankPay.SubscriptionID))
		require.NoError(t, s.ReconcilePayment(ctx, rankPay))
		a, err = store.read(ctx, alice)
		require.NoError(t, err)
		require.Nil(t, s.entitlements(alice, a, s.now()).Supporter)
		rankPay.SubscriptionEnded = false
		require.NoError(t, s.ReconcilePayment(ctx, rankPay))
		current := rankPay.PeriodEnd
		s.now = func() time.Time { return current }
		require.NoError(t, s.runDue(ctx))
		a, err = store.read(ctx, alice)
		require.NoError(t, err)
		require.Nil(t, s.entitlements(alice, a, s.now()).Supporter)
		balance(t, store, alice, 0, 100)

		past, err := store.history(ctx, alice, "", 10)
		require.NoError(t, err)
		require.Len(t, past, 3)
		require.True(t, slices.ContainsFunc(past, func(p *v1.EconomyPurchase) bool {
			return p.ProductId == "gems-500" && p.RefundedMinor == 200
		}))
		page, err := store.history(ctx, alice, past[0].Id, 1)
		require.NoError(t, err)
		require.Len(t, page, 1)
		require.Equal(t, past[1].Id, page[0].Id)
	})
}

type eventLog struct{ seen []string }

func (e *eventLog) Publish(_ context.Context, subject string, raw []byte) error {
	p := new(v1.EconomyPlayerChangedEvent)
	if err := proto.Unmarshal(raw, p); err != nil {
		return err
	}
	e.seen = append(e.seen, fmt.Sprintf("%s %s", subject, p.PlayerUuid))
	return nil
}

func TestOutbox(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		require.NoError(t, s.Grant(t.Context(), GrantRequest{
			PlayerUUID: alice, Coins: 15, ItemIDs: []string{"petal-pop"}, IdempotencyKey: "reward",
			Source: "growth.vote", Reason: "Test vote",
		}))
		bus := new(eventLog)
		require.NoError(t, s.flushEvents(t.Context(), bus))
		require.NoError(t, s.flushEvents(t.Context(), bus))
		require.ElementsMatch(t, []string{WalletSubject + " " + alice, LoadoutSubject + " " + alice}, bus.seen)
	})
}

func TestPurchaseChecksReviewedCatalogEntry(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		require.NoError(t, s.Grant(ctx, GrantRequest{PlayerUUID: alice, Source: "test", IdempotencyKey: "seed", Reason: "Testing", Coins: 300}))
		product := s.config.byID["petal-pop"]
		req := virtualPurchase{Payer: alice, Recipient: alice, Product: product.Id, Key: "quote", Currency: coins, Expected: proto.CloneOf(product)}
		product.Price.Coins = 200
		_, _, err := s.purchaseVirtual(ctx, req)
		require.ErrorIs(t, err, errStaleQuote)
		balance(t, store, alice, 300, 0)
		req.Expected = proto.CloneOf(product)
		purchase, _, err := s.purchaseVirtual(ctx, req)
		require.NoError(t, err)
		require.EqualValues(t, 200, purchase.Amount)
		product.Price.Coins = 250
		replayed, _, err := s.purchaseVirtual(ctx, req)
		require.NoError(t, err)
		require.True(t, proto.Equal(purchase, replayed))
		balance(t, store, alice, 100, 0)
	})
}

func TestResumeReservedRankCheckout(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		provider := new(testCheckout)
		s.UseCheckout(provider)
		s.config.StripePrices["lantern-monthly"] = "price_monthly"
		s.config.StripePrices["lantern-lifetime"] = "price_lifetime"
		ctx := t.Context()
		first, err := s.createCheckout(ctx, alice, "lantern-monthly", "first-key")
		require.NoError(t, err)
		second, err := s.createCheckout(ctx, alice, "lantern-monthly", "after-cancel")
		require.NoError(t, err)
		require.Equal(t, first, second)
		_, err = s.createCheckout(ctx, alice, "lantern-lifetime", "another-product")
		require.ErrorIs(t, err, errUnavailable)
		_, err = s.createCheckout(ctx, alice, "lantern-lifetime", "after-cancel")
		require.ErrorIs(t, err, errConflict)
	})
}
