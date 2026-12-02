package economy

import (
	"slices"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
)

func reservePayment(t *testing.T, s *Service, product, key string) Payment {
	t.Helper()
	provider := new(testCheckout)
	s.UseCheckout(provider)
	s.config.StripePrices[product] = "price_review"
	_, err := s.createCheckout(t.Context(), alice, product, key)
	require.NoError(t, err)
	order := provider.order
	return Payment{ID: "pi_" + key, OrderID: order.ID, Player: alice, Product: product,
		StripePrice: order.StripePrice, Currency: order.Currency, Amount: order.AmountMinor, PaidAt: s.now()}
}

func buyWithGems(t *testing.T, s *Service, recipient, product string) {
	t.Helper()
	_, _, err := s.purchaseVirtual(t.Context(), virtualPurchase{Payer: alice, Recipient: recipient,
		Product: product, Key: product, Currency: gems})
	require.NoError(t, err)
}

func TestGemPackDisputeRevokesAndRestoresPurchases(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		s.config.byID["gems-2400"].PackGems = 8450
		paid := reservePayment(t, s, "gems-2400", "pack")
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		buyWithGems(t, s, alice, "beacon-lifetime")
		buyWithGems(t, s, alice, "season-1-premium")
		buyWithGems(t, s, alice, "sea-crown")
		buyWithGems(t, s, bob, "supernova")
		rewardKey, err := fingerprint([]string{"pass", "season-1", "1", "2"})
		require.NoError(t, err)
		require.NoError(t, s.Grant(ctx, GrantRequest{PlayerUUID: alice, Source: "progression", IdempotencyKey: rewardKey,
			Reason: "Season 1 tier 1", Coins: 50, ItemIDs: []string{"petal-pop"}}))
		gift := s.config.byID["supernova"]
		_, err = s.equip(ctx, bob, gift.Slot, gift)
		require.NoError(t, err)
		balance(t, store, alice, 50, 250)

		paid.Disputed = paid.Amount
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		a, err := store.read(ctx, alice)
		require.NoError(t, err)
		require.Empty(t, a.Items)
		require.Empty(t, a.Entitlements)
		require.Zero(t, a.GemDebt)
		balance(t, store, alice, 0, 0)
		b, err := store.read(ctx, bob)
		require.NoError(t, err)
		require.Empty(t, b.Items)
		require.Empty(t, b.Equipped)
		history, err := store.history(ctx, alice, "", 10)
		require.NoError(t, err)
		require.Len(t, history, 5)
		require.True(t, !slices.ContainsFunc(history, func(p *v1.EconomyPurchase) bool { return !p.Reversed }))
		err = store.transact(ctx, []string{bob}, func(tx transaction) error {
			entries, err := tx.rewardEntries(bob, "stripe:")
			require.NoError(t, err)
			require.Len(t, entries, 1)
			require.Contains(t, entries[0].Reason, "Revoke supernova")
			return nil
		})
		require.NoError(t, err)

		paid.Disputed = 0
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		a, err = store.read(ctx, alice)
		require.NoError(t, err)
		require.Contains(t, a.Items, "sea-crown")
		require.Contains(t, a.Items, "petal-pop")
		require.Equal(t, "beacon", s.entitlements(alice, a, s.now()).GetSupporter().GetRankId())
		require.Equal(t, []string{"season-1"}, s.entitlements(alice, a, s.now()).PremiumSeasonIds)
		b, err = store.read(ctx, bob)
		require.NoError(t, err)
		require.Contains(t, b.Items, "supernova")
		require.Empty(t, b.Equipped)
		balance(t, store, alice, 50, 250)
	})
}

func TestPremiumPassRefundClawsBackClaims(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		paid := reservePayment(t, s, "season-1-premium", "pass")
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		reward := func(tier, track, item string, coins, gems int64) GrantRequest {
			key, err := fingerprint([]string{"pass", "season-1", tier, track})
			require.NoError(t, err)
			return GrantRequest{PlayerUUID: alice, Source: "progression", IdempotencyKey: key,
				Reason: "Season 1 tier " + tier, Coins: coins, Gems: gems, ItemIDs: []string{item}}
		}
		free := reward("1", "1", "ember-burst", 20, 0)
		premium := reward("1", "2", "petal-pop", 50, 50)
		late := reward("2", "2", "snowfall", 10, 10)
		require.NoError(t, s.Grant(ctx, free))
		require.NoError(t, s.Grant(ctx, premium))
		require.NoError(t, s.Grant(ctx, premium))
		item := s.config.byID["petal-pop"]
		_, err := s.equip(ctx, alice, item.Slot, item)
		require.NoError(t, err)
		for _, admin := range []adminChange{
			{Player: alice, Currency: coins, Delta: -60, Key: "spend-coins", Reason: "test spend"},
			{Player: alice, Currency: gems, Delta: -50, Key: "spend-gems", Reason: "test spend"},
		} {
			_, err := s.admin(ctx, admin)
			require.NoError(t, err)
		}
		paid.Refunded = paid.Amount
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		require.NoError(t, s.Grant(ctx, premium))
		require.NoError(t, s.Grant(ctx, late))
		a, err := store.read(ctx, alice)
		require.NoError(t, err)
		require.Empty(t, a.Entitlements)
		require.Empty(t, a.Equipped)
		require.NotContains(t, a.Items, "petal-pop")
		require.NotContains(t, a.Items, "snowfall")
		require.Contains(t, a.Items, "ember-burst")
		require.EqualValues(t, 40, a.CoinDebt)
		require.EqualValues(t, 50, a.GemDebt)
		balance(t, store, alice, 0, 0)

		require.NoError(t, s.Grant(ctx, GrantRequest{PlayerUUID: alice, Source: "test", IdempotencyKey: "repay",
			Reason: "test pay debt", Coins: 55, Gems: 60}))
		balance(t, store, alice, 15, 10)
		// A newly paid pass can restore the same receipt, including a delayed claim.
		newPass := reservePayment(t, s, "season-1-premium", "new_pass")
		require.NoError(t, s.ReconcilePayment(ctx, newPass))
		require.NoError(t, s.ReconcilePayment(ctx, newPass))
		balance(t, store, alice, 75, 70)
		a, err = store.read(ctx, alice)
		require.NoError(t, err)
		require.Contains(t, a.Items, "petal-pop")
		require.Contains(t, a.Items, "snowfall")
	})
}

func TestGemFundedStipendCannotPayDebt(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		now := s.now()
		s.now = func() time.Time { return now }
		require.NoError(t, s.Grant(ctx, GrantRequest{PlayerUUID: alice, Source: "test", IdempotencyKey: "rank",
			Reason: "test rank", Gems: 7500}))
		buyWithGems(t, s, alice, "beacon-lifetime")
		now = now.Add(time.Hour)
		paid := reservePayment(t, s, "gems-500", "newer_pack")
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		_, err := s.admin(ctx, adminChange{Player: alice, Currency: gems, Delta: -750, Key: "spent", Reason: "test spend"})
		require.NoError(t, err)
		paid.Refunded = paid.Amount
		require.NoError(t, s.ReconcilePayment(ctx, paid))
		now = now.AddDate(0, 1, 0)
		require.NoError(t, s.runDue(ctx))
		a, err := store.read(ctx, alice)
		require.NoError(t, err)
		require.EqualValues(t, 500, a.GemDebt)
		require.Zero(t, a.Gems)
		require.Equal(t, "beacon", s.entitlements(alice, a, now).GetSupporter().GetRankId())
		for _, recipient := range []string{alice, bob} {
			_, _, err := s.purchaseVirtual(ctx, virtualPurchase{Payer: alice, Recipient: recipient, Product: "supernova",
				Key: "debt", Currency: gems})
			require.ErrorIs(t, err, errFunds)
		}
		gems := reservePayment(t, s, "gems-1100", "repayment")
		require.NoError(t, s.ReconcilePayment(ctx, gems))
		balance(t, store, alice, 0, 600)
	})
}
