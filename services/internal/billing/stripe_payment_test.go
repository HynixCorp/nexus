package billing

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const fixtureCreator = "66c3a368-6765-41ac-a5ee-b80b63892526"
const fixtureGems = v1.EconomyCurrency_ECONOMY_CURRENCY_GEMS

type stripePaymentTest struct {
	t       *testing.T
	mock    *stripeMock
	service *economy.Service
	client  nexusv1connect.EconomyServiceClient
	admin   nexusv1connect.EconomyServiceClient
	webhook http.Handler
	pool    *pgxpool.Pool
	prices  map[string]string
	now     time.Time
}

func TestStripeMockPayments(t *testing.T) {
	endpoint := stripeMockURL(t)
	for _, scenario := range []struct {
		name string
		run  func(*stripePaymentTest)
	}{
		{"gem_pack_dispute", (*stripePaymentTest).gemDispute},
		{"late_paid_invoice", (*stripePaymentTest).lateInvoice},
		{"failed_refund", (*stripePaymentTest).failedRefund},
		{"refund_and_mismatch", (*stripePaymentTest).refundAndMismatch},
		{"pass_refund_and_dispute_win", (*stripePaymentTest).passReversal},
		{"lantern_subscription", func(p *stripePaymentTest) { p.monthly("lantern", 399, 100) }},
		{"beacon_subscription", func(p *stripePaymentTest) { p.monthly("beacon", 799, 250) }},
		{"lifetime_supporters", (*stripePaymentTest).lifetime},
	} {
		t.Run(scenario.name, func(t *testing.T) {
			eachStripeEconomyStore(t, func(t *testing.T, econ economy.Store, billing Store, pool *pgxpool.Pool) {
				p := newStripePaymentTest(t, endpoint, econ, billing, pool)
				scenario.run(p)
				require.Equal(t, 1, p.mock.count(http.MethodPost, "customers"))
			})
		})
	}
}

func newStripePaymentTest(t *testing.T, endpoint string, econ economy.Store, billing Store, pool *pgxpool.Pool) *stripePaymentTest {
	t.Helper()
	mock := newStripeMock(t, endpoint)
	cfg, err := economy.LoadConfig("")
	require.NoError(t, err)
	cfg.StripePrices, err = BootstrapEconomyStripe(t.Context(), cfg, mockStripeKey, mock.server.URL)
	require.NoError(t, err)
	cfg.Creators["spark"] = economy.Creator{PlayerUUID: fixtureCreator, BasisPoints: 1000}
	service := economy.NewService(cfg, econ)
	adapter, err := NewStripe(StripeConfig{
		Enabled: true, Origin: "https://nexus.test", APIURL: mock.server.URL, SecretKey: mockStripeKey, WebhookSecret: testSecret,
		ProPrice: "price_pro", PlusPrice: "price_plus", Economy: service,
	}, billing)
	require.NoError(t, err)
	service.UseCheckout(adapter.(*Stripe))
	public, secret, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	_, browserKey, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	const origin = "https://nexus.test"
	browser, err := webauth.New(webauth.Config{
		SigningKey: browserKey, ServiceKey: public, Origin: origin, Store: webauth.NewMemoryStore(),
	})
	require.NoError(t, err)
	proxyToken, err := platform.SignToken(secret, platform.Claims{Subject: "proxy:test", Role: "proxy"})
	require.NoError(t, err)
	issue := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: testPlayer, Name: "Buyer"}})
	issue.Header().Set("Authorization", "Bearer "+proxyToken)
	code, err := browser.CreateLinkCode(t.Context(), issue)
	require.NoError(t, err)
	redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: code.Msg.Code})
	redeem.Header().Set("Origin", origin)
	session, err := browser.RedeemLinkCode(t.Context(), redeem)
	require.NoError(t, err)
	cookies := (&http.Response{Header: session.Header()}).Cookies()
	require.NotEmpty(t, cookies)

	_, handler := service.Handler(public, nil, nil)
	api := httptest.NewServer(browser.Middleware(handler))
	t.Cleanup(api.Close)
	sessionAuth := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			req.Header().Set("Origin", origin)
			req.Header().Set("Cookie", cookies[0].Name+"="+cookies[0].Value)
			return next(ctx, req)
		}
	}))
	token, err := platform.SignToken(secret, platform.Claims{Subject: "admin:test", Role: "admin"})
	require.NoError(t, err)
	adminAuth := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			req.Header().Set("Authorization", "Bearer "+token)
			return next(ctx, req)
		}
	}))
	p := &stripePaymentTest{
		t: t, mock: mock, service: service, webhook: adapter.(*Stripe).Webhook(), pool: pool,
		client: nexusv1connect.NewEconomyServiceClient(api.Client(), api.URL, sessionAuth),
		admin:  nexusv1connect.NewEconomyServiceClient(api.Client(), api.URL, adminAuth),
		prices: cfg.StripePrices, now: time.Now().UTC().Truncate(time.Second),
	}
	p.creator("SPARK")
	return p
}

type checkoutFixture struct {
	customer string
	metadata map[string]string
}

func (p *stripePaymentTest) checkout(product string, monthly bool) checkoutFixture {
	p.t.Helper()
	count := p.mock.count(http.MethodPost, "checkout/sessions")
	req := &v1.CreateEconomyCheckoutRequest{ProductId: product, IdempotencyKey: product}
	first, err := p.client.CreateEconomyCheckout(p.t.Context(), connect.NewRequest(req))
	require.NoError(p.t, err)
	retry, err := p.client.CreateEconomyCheckout(p.t.Context(), connect.NewRequest(req))
	require.NoError(p.t, err)
	require.Equal(p.t, first.Msg.CheckoutUrl, retry.Msg.CheckoutUrl)
	require.Equal(p.t, count+1, p.mock.count(http.MethodPost, "checkout/sessions"))

	p.mock.mu.Lock()
	got := p.mock.checkouts[product]
	p.mock.mu.Unlock()
	require.Equal(p.t, got.url, first.Msg.CheckoutUrl)
	target, err := url.Parse(got.url)
	require.NoError(p.t, err)
	require.Equal(p.t, "https", target.Scheme)
	require.Equal(p.t, "checkout.stripe.com", target.Hostname())

	mode, child := "payment", "payment_intent_data"
	if monthly {
		mode, child = "subscription", "subscription_data"
	}
	for key, want := range map[string]string{
		"mode": mode, "client_reference_id": testPlayer, "line_items[0][price]": p.prices[product], "line_items[0][quantity]": "1",
		"payment_method_types[0]": "card", "automatic_tax[enabled]": "false", "adaptive_pricing[enabled]": "false", "allow_promotion_codes": "false",
		"success_url": "https://nexus.test/store?checkout=complete", "cancel_url": "https://nexus.test/store",
	} {
		require.Equal(p.t, want, got.form.Get(key), key)
	}
	customer := got.form.Get("customer")
	require.True(p.t, validStripeID(customer, "cus_"), customer)
	order := got.form.Get("metadata[" + economyOrder + "]")
	require.NotEmpty(p.t, order)
	require.Equal(p.t, "nexus-economy-"+order, got.key)
	metadata := map[string]string{
		economyOrder: order, "nexus_player": testPlayer, "nexus_economy_product": product,
		"nexus_economy_price": p.prices[product], "nexus_creator_code": "spark",
	}
	for key, want := range metadata {
		require.Equal(p.t, want, got.form.Get("metadata["+key+"]"), key)
		require.Equal(p.t, want, got.form.Get(child+"[metadata]["+key+"]"), key)
	}
	return checkoutFixture{customer, metadata}
}

func (p *stripePaymentTest) setRead(path string, payload any) {
	p.mock.mu.Lock()
	defer p.mock.mu.Unlock()
	p.mock.reads["/v1/"+path] = payload
}

func (p *stripePaymentTest) setCharge(c checkoutFixture, id, currency string, amount, refunded int64, dispute string) {
	chargeID := "ch_" + id
	p.setRead("payment_intents/"+id, map[string]any{
		"id": id, "status": "succeeded", "customer": c.customer, "latest_charge": chargeID,
		"amount_received": amount, "currency": currency, "metadata": c.metadata,
	})
	p.setRead("charges/"+chargeID, map[string]any{
		"id": chargeID, "payment_intent": id, "customer": c.customer, "amount": amount, "currency": currency,
		"amount_refunded": refunded, "created": p.now.Unix(), "disputed": dispute != "",
	})
	if dispute != "" {
		p.setRead("disputes?charge="+chargeID+"&limit=100", map[string]any{
			"data": []map[string]any{{"id": "dp_" + id, "status": dispute, "amount": amount}},
		})
	}
}

func (p *stripePaymentTest) event(kind string, object any) {
	p.t.Helper()
	sendStripeEvent(p.t, p.webhook, kind, object, true, http.StatusNoContent)
}

func (p *stripePaymentTest) complete(c checkoutFixture, intent string) {
	p.t.Helper()
	p.event("checkout.session.completed", stripeObject{Customer: c.customer, Metadata: c.metadata, PaymentIntent: intent, PaymentStatus: "paid"})
}

func (p *stripePaymentTest) wallet(coins, gems int64) {
	p.t.Helper()
	res, err := p.client.GetWallet(p.t.Context(), connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: testPlayer}))
	require.NoError(p.t, err)
	require.Equal(p.t, coins, res.Msg.Wallet.Coins)
	require.Equal(p.t, gems, res.Msg.Wallet.Gems)
	if p.pool != nil {
		var ledgerCoins, ledgerGems int64
		require.NoError(p.t, p.pool.QueryRow(p.t.Context(), `SELECT COALESCE(SUM(coins),0), COALESCE(SUM(gems),0)
			FROM economy_journal WHERE player_uuid=$1`, testPlayer).Scan(&ledgerCoins, &ledgerGems))
		require.Equal(p.t, coins, ledgerCoins, "coin journal")
		require.Equal(p.t, gems, ledgerGems, "gem journal")
	}
}

func (p *stripePaymentTest) access(rank string, pass bool) *v1.EconomyEntitlements {
	p.t.Helper()
	res, err := p.client.GetEntitlements(p.t.Context(), connect.NewRequest(&v1.GetEntitlementsRequest{PlayerUuid: testPlayer}))
	require.NoError(p.t, err)
	access := res.Msg.Entitlements
	require.Equal(p.t, rank, access.GetSupporter().GetRankId())
	if pass {
		require.Equal(p.t, []string{"season-1"}, access.PremiumSeasonIds)
	} else {
		require.Empty(p.t, access.PremiumSeasonIds)
	}
	return access
}

func (p *stripePaymentTest) inventory(player string, want ...string) {
	p.t.Helper()
	res, err := p.admin.GetInventory(p.t.Context(), connect.NewRequest(&v1.GetInventoryRequest{PlayerUuid: player}))
	require.NoError(p.t, err)
	ids := make([]string, 0, len(res.Msg.Items))
	for _, item := range res.Msg.Items {
		ids = append(ids, item.ItemId)
	}
	require.ElementsMatch(p.t, want, ids)
}

func (p *stripePaymentTest) creator(code string) {
	p.t.Helper()
	_, err := p.client.SetCreatorCode(p.t.Context(), connect.NewRequest(&v1.SetCreatorCodeRequest{PlayerUuid: testPlayer, Code: code}))
	require.NoError(p.t, err)
}

func (p *stripePaymentTest) payout(gross, reversed, commission int64) {
	p.t.Helper()
	res, err := p.admin.GetCreatorPayouts(p.t.Context(), connect.NewRequest(&v1.GetCreatorPayoutsRequest{
		From: timestamppb.New(p.now.Add(-time.Hour)), Until: timestamppb.New(p.now.Add(time.Hour)),
	}))
	require.NoError(p.t, err)
	require.Len(p.t, res.Msg.Payouts, 1)
	got := res.Msg.Payouts[0]
	require.Equal(p.t, "spark", got.CreatorCode)
	require.Equal(p.t, "usd", got.Currency)
	require.Equal(p.t, gross, got.GrossMinor)
	require.Equal(p.t, reversed, got.RefundedMinor)
	require.Equal(p.t, commission, got.PayoutMinor)
}

func (p *stripePaymentTest) claimPremiumReward() {
	p.t.Helper()
	// Use the progression outbox's deterministic receipt through the economy grant boundary.
	key := sha256.Sum256([]byte(`["pass","season-1","1","2"]`))
	require.NoError(p.t, p.service.Grant(p.t.Context(), economy.GrantRequest{
		PlayerUUID: testPlayer, Source: "progression", IdempotencyKey: fmt.Sprintf("%x", key), Reason: "Season 1 tier 1",
		Coins: 50, ItemIDs: []string{"petal-pop"},
	}))
}

func (p *stripePaymentTest) history() []*v1.EconomyPurchase {
	p.t.Helper()
	res, err := p.client.ListEconomyPurchases(p.t.Context(), connect.NewRequest(&v1.ListEconomyPurchasesRequest{PlayerUuid: testPlayer}))
	require.NoError(p.t, err)
	return res.Msg.Purchases
}

func (p *stripePaymentTest) gemDispute() {
	checkout := p.checkout("gems-1100", false)
	p.creator("") // The reserved creator is retained even if the wallet changes.
	const intent = "pi_gems1100"
	p.setCharge(checkout, intent, "usd", 999, 0, "")
	sendStripeEvent(p.t, p.webhook, "checkout.session.completed", stripeObject{
		Metadata: checkout.metadata, PaymentIntent: intent, PaymentStatus: "paid",
	}, false, http.StatusBadRequest)
	p.wallet(0, 0)
	p.complete(checkout, intent)
	p.complete(checkout, intent)
	p.wallet(0, 1100)
	p.payout(999, 0, 99)

	for _, product := range []string{"season-1-premium", "sea-crown"} {
		_, err := p.client.PurchaseProduct(p.t.Context(), connect.NewRequest(&v1.PurchaseProductRequest{
			PlayerUuid: testPlayer, ProductId: product, IdempotencyKey: "gem-" + product, Currency: fixtureGems,
		}))
		require.NoError(p.t, err)
	}
	_, err := p.client.GiftProduct(p.t.Context(), connect.NewRequest(&v1.GiftProductRequest{
		PlayerUuid: testPlayer, RecipientUuid: fixtureCreator, ProductId: "supernova", IdempotencyKey: "gift-supernova", Currency: fixtureGems,
	}))
	require.NoError(p.t, err)
	p.claimPremiumReward()
	p.access("", true)
	p.wallet(50, 150)
	p.inventory(testPlayer, "petal-pop", "sea-crown")
	p.inventory(fixtureCreator, "supernova")

	p.setCharge(checkout, intent, "usd", 999, 0, "needs_response")
	p.event("charge.dispute.created", stripeObject{PaymentIntent: intent})
	p.event("charge.dispute.created", stripeObject{PaymentIntent: intent})
	p.wallet(0, 0)
	p.access("", false)
	p.inventory(testPlayer)
	p.inventory(fixtureCreator)
	p.payout(999, 999, 0)
	reversed := p.history()
	require.Len(p.t, reversed, 4)
	for _, purchase := range reversed {
		require.True(p.t, purchase.Reversed, purchase.ProductId)
	}

	p.setCharge(checkout, intent, "usd", 999, 0, "won")
	p.event("charge.dispute.closed", stripeObject{PaymentIntent: intent})
	p.event("charge.dispute.closed", stripeObject{PaymentIntent: intent})
	p.wallet(50, 150)
	p.access("", true)
	p.inventory(testPlayer, "petal-pop", "sea-crown")
	p.inventory(fixtureCreator, "supernova")
	p.payout(999, 0, 99)
	for _, purchase := range p.history() {
		require.False(p.t, purchase.Reversed, purchase.ProductId)
	}
}

func (p *stripePaymentTest) refundAndMismatch() {
	checkout := p.checkout("gems-500", false)
	const intent = "pi_gems500"
	p.setCharge(checkout, intent, "usd", 499, 0, "")
	p.complete(checkout, intent)
	p.wallet(0, 500)
	p.setCharge(checkout, intent, "usd", 499, 199, "")
	p.event("charge.refunded", stripeObject{PaymentIntent: intent})
	p.wallet(0, 301)
	p.payout(499, 199, 30)
	p.setCharge(checkout, intent, "usd", 499, 499, "")
	p.event("refund.updated", stripeObject{PaymentIntent: intent})
	p.wallet(0, 0)
	p.payout(499, 499, 0)

	bad := p.checkout("gems-2400", false)
	p.setCharge(bad, "pi_mismatch", "eur", 1999, 0, "")
	p.complete(bad, "pi_mismatch")
	p.complete(bad, "pi_mismatch")
	p.wallet(0, 0)
	p.access("", false)
	p.payout(499, 499, 0)
	require.Len(p.t, p.history(), 1)
	if p.pool != nil {
		var count int
		var expected, observed string
		require.NoError(p.t, p.pool.QueryRow(p.t.Context(), `SELECT COUNT(*), MAX(expected->>'Currency'), MAX(observed->>'Currency')
			FROM economy_payment_exceptions WHERE payment_id='pi_mismatch'`).Scan(&count, &expected, &observed))
		require.Equal(p.t, 1, count)
		require.Equal(p.t, "usd", expected)
		require.Equal(p.t, "eur", observed)
	}
}

func (p *stripePaymentTest) passReversal() {
	checkout := p.checkout("season-1-premium", false)
	const intent = "pi_premium"
	p.setCharge(checkout, intent, "usd", 799, 0, "")
	p.complete(checkout, intent)
	p.access("", true)
	p.claimPremiumReward()
	p.wallet(50, 0)
	p.inventory(testPlayer, "petal-pop")

	p.setCharge(checkout, intent, "usd", 799, 0, "under_review")
	p.event("charge.dispute.created", stripeObject{PaymentIntent: intent})
	p.access("", false)
	p.wallet(0, 0)
	p.inventory(testPlayer)
	p.payout(799, 799, 0)

	p.setCharge(checkout, intent, "usd", 799, 0, "won")
	p.event("charge.dispute.closed", stripeObject{PaymentIntent: intent})
	p.access("", true)
	p.wallet(50, 0)
	p.inventory(testPlayer, "petal-pop")
	p.payout(799, 0, 79)

	p.setCharge(checkout, intent, "usd", 799, 799, "won")
	p.event("charge.refunded", stripeObject{PaymentIntent: intent})
	p.access("", false)
	p.wallet(0, 0)
	p.inventory(testPlayer)
	p.payout(799, 799, 0)
}

func (p *stripePaymentTest) failedRefund() {
	checkout := p.checkout("gems-500", false)
	const intent = "pi_refundfailed"
	p.setCharge(checkout, intent, "usd", 499, 0, "")
	p.complete(checkout, intent)
	p.setCharge(checkout, intent, "usd", 499, 499, "")
	p.event("charge.refunded", stripeObject{PaymentIntent: intent})
	p.wallet(0, 0)
	p.setCharge(checkout, intent, "usd", 499, 0, "")
	for range 2 {
		p.event("refund.failed", stripeObject{PaymentIntent: intent})
	}
	p.wallet(0, 500)
	p.payout(499, 0, 49)
}

func (p *stripePaymentTest) lateInvoice() {
	checkout := p.checkout("lantern-monthly", true)
	const sub = "sub_late"
	start := time.Date(p.now.Year(), p.now.Month(), 1, 0, 0, 0, 0, time.UTC)
	p.setSubscription(checkout, sub, "in_new", "active")
	p.setInvoice(checkout, sub, "in_new", 399, start, start.AddDate(0, 1, 0))
	p.event("invoice.paid", stripeObject{ID: "in_new"})
	p.wallet(0, 100)
	p.setInvoice(checkout, sub, "in_old", 399, start.AddDate(0, -1, 0), start)
	for range 2 {
		p.event("invoice.paid", stripeObject{ID: "in_old"})
	}
	p.wallet(0, 200)
	p.access("lantern", false)
}

func (p *stripePaymentTest) monthly(rank string, amount, stipend int64) {
	checkout := p.checkout(rank+"-monthly", true)
	sub := "sub_" + rank
	invoice := "in_" + rank + "_0"
	start := time.Date(p.now.Year(), p.now.Month(), 1, 0, 0, 0, 0, time.UTC)
	end := start.AddDate(0, 1, 0)
	p.setSubscription(checkout, sub, invoice, "active")
	p.setInvoice(checkout, sub, invoice, amount, start, end)
	p.event("checkout.session.completed", stripeObject{
		Customer: checkout.customer, Metadata: checkout.metadata, Subscription: sub, PaymentStatus: "paid",
	})
	require.True(p.t, end.Equal(p.access(rank, false).SupporterExpiresAt.AsTime()))
	p.wallet(0, stipend)
	p.payout(amount, 0, amount/10)

	renewal := "in_" + rank + "_1"
	p.setSubscription(checkout, sub, renewal, "active")
	p.setInvoice(checkout, sub, renewal, amount, end, end.AddDate(0, 1, 0))
	p.event("invoice.paid", stripeObject{ID: renewal})
	p.event("invoice.payment_succeeded", stripeObject{ID: renewal})
	require.True(p.t, end.AddDate(0, 1, 0).Equal(p.access(rank, false).SupporterExpiresAt.AsTime()))
	p.wallet(0, 2*stipend)
	p.payout(2*amount, 0, 2*(amount/10))

	p.setSubscription(checkout, sub, renewal, "canceled")
	p.event("customer.subscription.deleted", stripeObject{ID: sub, Customer: checkout.customer, Metadata: checkout.metadata})
	p.access("", false)
	p.wallet(0, 2*stipend)
	p.payout(2*amount, 0, 2*(amount/10))
	require.Len(p.t, p.history(), 2)
}

func (p *stripePaymentTest) setSubscription(c checkoutFixture, id, invoice, status string) {
	p.setRead("subscriptions/"+id, stripeObject{
		ID: id, Customer: c.customer, Status: status, LatestInvoice: invoice, Metadata: c.metadata,
	})
}

func (p *stripePaymentTest) setInvoice(c checkoutFixture, sub, id string, amount int64, start, end time.Time) {
	intent := "pi_" + id
	p.setRead("invoices/"+id, map[string]any{
		"id": id, "customer": c.customer, "status": "paid", "amount_paid": amount, "currency": "usd", "created": start.Unix(),
		"parent": map[string]any{"subscription_details": map[string]any{"subscription": sub, "metadata": c.metadata}},
		"lines": map[string]any{"data": []map[string]any{{
			"pricing": map[string]any{"price_details": map[string]string{"price": c.metadata["nexus_economy_price"]}},
			"period":  map[string]int64{"start": start.Unix(), "end": end.Unix()},
		}}},
	})
	p.setRead("invoice_payments?invoice="+id+"&limit=2&status=paid", map[string]any{
		"data": []map[string]any{{"invoice": id, "amount_paid": amount, "payment": map[string]string{"payment_intent": intent}}},
	})
	c.metadata = nil // Stripe's invoice PaymentIntent has no copied subscription metadata.
	p.setCharge(c, intent, "usd", amount, 0, "")
}

func (p *stripePaymentTest) lifetime() {
	for _, tc := range []struct {
		rank   string
		amount int64
		gems   int64
	}{{"lantern", 3499, 100}, {"beacon", 7499, 250}} {
		checkout := p.checkout(tc.rank+"-lifetime", false)
		intent := "pi_" + tc.rank + "_lifetime"
		p.setCharge(checkout, intent, "usd", tc.amount, 0, "")
		p.complete(checkout, intent)
		require.Nil(p.t, p.access(tc.rank, false).SupporterExpiresAt)
		p.wallet(0, tc.gems)
	}
	p.payout(10998, 0, 1098)
	history := p.history()
	require.Len(p.t, history, 2)
	amounts := []int64{history[0].GetRealMoney().GetAmountMinor(), history[1].GetRealMoney().GetAmountMinor()}
	require.ElementsMatch(p.t, []int64{3499, 7499}, amounts)
}
