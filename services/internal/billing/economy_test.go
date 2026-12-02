package billing

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
)

func TestStripeEconomyWebhook(t *testing.T) {
	eachStripeEconomyStore(t, func(t *testing.T, econ economy.Store, store Store, pool *pgxpool.Pool) {
		require.NoError(t, store.WithAccount(t.Context(), testPlayer, func(a Account) error { return a.SetCustomer(testCustomer) }))
		testEconomyWebhook(t, econ, store, pool)
	})
}

func eachStripeEconomyStore(t *testing.T, run func(*testing.T, economy.Store, Store, *pgxpool.Pool)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) {
		run(t, economy.NewMemoryStore(), &testStore{}, nil)
	})
	t.Run("postgres", func(t *testing.T) {
		dbURL := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if dbURL == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		admin, err := pgxpool.New(t.Context(), dbURL)
		require.NoError(t, err)
		t.Cleanup(admin.Close)
		schema := "stripe_economy_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = admin.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := admin.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			require.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(dbURL)
		require.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		// Billing and economy must commit on one connection during a callback.
		cfg.MaxConns = 2
		pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		e, err := economy.NewPostgresStore(t.Context(), pool)
		require.NoError(t, err)
		b, err := NewPostgresStore(t.Context(), pool, func(context.Context, pgx.Tx, string, string) error { return nil })
		require.NoError(t, err)
		run(t, e, b, pool)
	})
}

func sendStripeEvent(t *testing.T, webhook http.Handler, kind string, object any, signed bool, want int) {
	t.Helper()
	body, err := json.Marshal(map[string]any{"type": kind, "livemode": false, "data": map[string]any{"object": object}})
	require.NoError(t, err)
	req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/webhooks/stripe", bytes.NewReader(body))
	stamp := time.Now().Unix()
	mac := hmac.New(sha256.New, []byte(testSecret))
	fmt.Fprintf(mac, "%d.%s", stamp, body)
	if signed {
		req.Header.Set("Stripe-Signature", fmt.Sprintf("t=%d,v1=%x", stamp, mac.Sum(nil)))
	}
	w := httptest.NewRecorder()
	webhook.ServeHTTP(w, req)
	require.Equal(t, want, w.Code, w.Body.String())
}

func testEconomyWebhook(t *testing.T, econ economy.Store, store Store, pool *pgxpool.Pool) {
	t.Helper()
	ctx := t.Context()
	cfg, err := economy.LoadConfig("")
	require.NoError(t, err)
	const recipient = "66c3a368-6765-41ac-a5ee-b80b63892526"
	cfg.Creators["spark"] = economy.Creator{PlayerUUID: recipient, BasisPoints: 1000}
	service := economy.NewService(cfg, econ)
	now := time.Now().UTC()
	type terms struct {
		product, id string
		amount      int64
		month       bool
	}
	type fixture struct {
		Metadata                    map[string]string
		Price                       terms
		Refund                      int64
		Dispute, SubStatus          string
		PaidCurrency, InvoicedPrice string
		PaidAmount                  int64
	}
	prices := []terms{{"gems-500", "price_gems", 499, false}, {"season-1-premium", "price_pass", 799, false},
		{"beacon-monthly", "price_beacon", 799, true}, {"gems-1100", "price_wrong_currency", 999, false},
		{"gems-2400", "price_wrong_amount", 1999, false}}
	byPrice := make(map[string]terms)
	for _, term := range prices {
		cfg.StripePrices[term.product] = term.id
		byPrice[term.id] = term
	}
	fixtures := make(map[string]*fixture)
	var fixturesMu sync.Mutex
	// The fake provider serializes fixture mutation with its HTTP worker.
	changes := make(chan func(), 1)
	adapter := fakeAdapter(t, store, func(w http.ResponseWriter, r *http.Request) {
		fixturesMu.Lock()
		defer fixturesMu.Unlock()
		select {
		case change := <-changes:
			change()
		default:
		}
		var out any
		id := strings.TrimPrefix(r.URL.Path, "/v1/")
		kind, suffix, _ := strings.Cut(id, "/")
		switch kind {
		case "prices":
			term := byPrice[suffix]
			price := map[string]any{"active": true, "currency": "usd", "unit_amount": term.amount}
			if term.month {
				price["recurring"] = map[string]any{"interval": "month", "interval_count": 1, "usage_type": "licensed"}
			}
			out = price
		case "checkout":
			if err := r.ParseForm(); err != nil {
				t.Error(err)
			}
			term := byPrice[r.Form.Get("line_items[0][price]")]
			metadata := make(map[string]string)
			mode, child := "payment", "payment_intent_data"
			if term.month {
				mode, child = "subscription", "subscription_data"
			}
			if r.Form.Get("mode") != mode {
				t.Errorf("checkout mode %q", r.Form.Get("mode"))
			}
			if r.Form.Get("automatic_tax[enabled]") != "false" || r.Form.Get("adaptive_pricing[enabled]") != "false" {
				t.Error("economy checkout must preserve the reserved currency and price")
			}
			for _, key := range []string{economyOrder, "nexus_player", "nexus_economy_product", "nexus_economy_price", "nexus_creator_code"} {
				metadata[key] = r.Form.Get("metadata[" + key + "]")
				if metadata[key] != r.Form.Get(child+"[metadata]["+key+"]") {
					t.Errorf("metadata mismatch for %s", key)
				}
			}
			if got := r.Header.Get("Idempotency-Key"); !strings.HasSuffix(got, metadata[economyOrder]) || metadata["nexus_creator_code"] != "spark" {
				t.Errorf("invalid checkout idempotency or creator metadata %q %v", got, metadata)
			}
			fixtures[term.id] = &fixture{Metadata: metadata, Price: term, SubStatus: "active",
				PaidCurrency: "usd", PaidAmount: term.amount, InvoicedPrice: term.id}
			out = map[string]any{"url": "https://checkout.stripe.test/session"}
		case "payment_intents":
			f := fixtures["price_"+strings.TrimPrefix(suffix, "pi_")]
			out = map[string]any{"id": suffix, "status": "succeeded", "customer": testCustomer, "latest_charge": "ch_" + suffix,
				"amount_received": f.PaidAmount, "currency": f.PaidCurrency}
			if !f.Price.month {
				out.(map[string]any)["metadata"] = f.Metadata
			}
		case "charges":
			intent := strings.TrimPrefix(suffix, "ch_")
			f := fixtures["price_"+strings.TrimPrefix(intent, "pi_")]
			out = map[string]any{"id": suffix, "payment_intent": intent, "customer": testCustomer,
				"amount": f.PaidAmount, "currency": f.PaidCurrency, "amount_refunded": f.Refund,
				"created": now.Unix(), "disputed": f.Dispute != ""}
		case "disputes":
			intent := strings.TrimPrefix(r.URL.Query().Get("charge"), "ch_pi_")
			f := fixtures["price_"+intent]
			out = map[string]any{"data": []map[string]any{{"id": "dp_test", "status": f.Dispute, "amount": f.Price.amount}}}
		case "subscriptions":
			f := fixtures["price_beacon"]
			out = map[string]any{"id": "sub_beacon", "customer": testCustomer, "status": f.SubStatus,
				"latest_invoice": "in_beacon", "metadata": f.Metadata}
		case "invoices":
			f := fixtures["price_beacon"]
			out = map[string]any{"id": "in_beacon", "status": "paid", "customer": testCustomer,
				"amount_paid": f.Price.amount, "currency": "usd", "created": now.Unix(),
				"parent": map[string]any{"subscription_details": map[string]any{"subscription": "sub_beacon", "metadata": f.Metadata}},
				"lines": map[string]any{"data": []map[string]any{{
					"pricing": map[string]any{"price_details": map[string]any{"price": f.InvoicedPrice}},
					"period":  map[string]int64{"start": now.Unix(), "end": now.AddDate(0, 1, 0).Unix()},
				}}},
			}
		case "invoice_payments":
			out = map[string]any{"data": []map[string]any{{"amount_paid": 799, "invoice": "in_beacon",
				"payment": map[string]string{"payment_intent": "pi_beacon"}}}}
		default:
			t.Errorf("unexpected Stripe request %s", r.URL.Path)
			http.NotFound(w, r)
			return
		}
		if err := json.NewEncoder(w).Encode(out); err != nil {
			t.Error(err)
		}
	})
	adapter.config.Economy = service
	service.UseCheckout(adapter)
	public, secret, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	token, err := platform.SignToken(secret, platform.Claims{Subject: "admin:test", Role: "admin"})
	require.NoError(t, err)
	_, handler := service.Handler(public, nil, nil)
	api := httptest.NewServer(handler)
	t.Cleanup(api.Close)
	auth := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			req.Header().Set("Authorization", "Bearer "+token)
			return next(ctx, req)
		}
	}))
	client := nexusv1connect.NewEconomyServiceClient(api.Client(), api.URL, auth)
	_, err = client.SetCreatorCode(ctx, connect.NewRequest(&v1.SetCreatorCodeRequest{PlayerUuid: testPlayer, Code: "SPARK"}))
	require.NoError(t, err)
	checkout := func(id string) {
		t.Helper()
		request := connect.NewRequest(&v1.CreateEconomyCheckoutRequest{PlayerUuid: testPlayer, ProductId: id, IdempotencyKey: id})
		first, err := client.CreateEconomyCheckout(ctx, request)
		require.NoError(t, err)
		require.Equal(t, "https://checkout.stripe.test/session", first.Msg.CheckoutUrl)
		retry, err := client.CreateEconomyCheckout(ctx, request)
		require.NoError(t, err)
		require.Equal(t, first.Msg.CheckoutUrl, retry.Msg.CheckoutUrl)
	}
	send := func(kind string, object map[string]any, signed bool, want int) {
		t.Helper()
		sendStripeEvent(t, adapter.Webhook(), kind, object, signed, want)
	}
	wallet := func(want int64) {
		t.Helper()
		res, err := client.GetWallet(ctx, connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: testPlayer}))
		require.NoError(t, err)
		require.Equal(t, want, res.Msg.Wallet.Gems)
	}
	access := func(wantRank string, wantSeason bool) {
		t.Helper()
		res, err := client.GetEntitlements(ctx, connect.NewRequest(&v1.GetEntitlementsRequest{PlayerUuid: testPlayer}))
		require.NoError(t, err)
		require.Equal(t, wantRank, res.Msg.Entitlements.GetSupporter().GetRankId())
		require.Equal(t, wantSeason, len(res.Msg.Entitlements.PremiumSeasonIds) > 0)
	}
	oneTime := func(kind string, closed bool, want int, adjust ...func(*fixture)) {
		t.Helper()
		// Capture metadata on the provider worker. It is stored for the checkout
		// and retrieved independently for subsequent signed webhook delivery.
		var md map[string]string
		done := make(chan struct{})
		changes <- func() {
			f := fixtures["price_"+kind]
			for _, update := range adjust {
				update(f)
			}
			md = f.Metadata
			close(done)
		}
		response, err := http.Get(adapter.config.APIURL + "/v1/prices/price_" + kind)
		require.NoError(t, err)
		require.NoError(t, response.Body.Close())
		<-done
		send("checkout.session.completed", map[string]any{
			"payment_status": "paid", "metadata": md, "payment_intent": "pi_" + kind, "customer": testCustomer,
		}, closed, want)
	}
	checkout("gems-500")
	oneTime("gems", false, http.StatusBadRequest)
	wallet(0)
	oneTime("gems", true, http.StatusNoContent)
	oneTime("gems", true, http.StatusNoContent)
	wallet(500)
	_, err = client.GiftProduct(ctx, connect.NewRequest(&v1.GiftProductRequest{
		PlayerUuid: testPlayer, RecipientUuid: recipient, ProductId: "supernova", IdempotencyKey: "gift",
		Currency: v1.EconomyCurrency_ECONOMY_CURRENCY_GEMS,
	}))
	require.NoError(t, err)
	inventory, err := client.GetInventory(ctx, connect.NewRequest(&v1.GetInventoryRequest{PlayerUuid: recipient}))
	require.NoError(t, err)
	require.Len(t, inventory.Msg.Items, 1)
	changes <- func() { fixtures["price_gems"].Refund = 499 }
	send("charge.refunded", map[string]any{"payment_intent": "pi_gems"}, true, http.StatusNoContent)
	wallet(0)
	inventory, err = client.GetInventory(ctx, connect.NewRequest(&v1.GetInventoryRequest{PlayerUuid: recipient}))
	require.NoError(t, err)
	require.Empty(t, inventory.Msg.Items)

	checkout("season-1-premium")
	oneTime("pass", true, http.StatusNoContent)
	access("", true)
	changes <- func() { fixtures["price_pass"].Dispute = "under_review" }
	send("charge.dispute.created", map[string]any{"payment_intent": "pi_pass"}, true, http.StatusNoContent)
	access("", false)
	changes <- func() { fixtures["price_pass"].Dispute = "won" }
	send("charge.dispute.closed", map[string]any{"payment_intent": "pi_pass"}, true, http.StatusNoContent)
	access("", true)

	checkout("gems-1100")
	oneTime("wrong_currency", true, http.StatusNoContent, func(f *fixture) { f.PaidCurrency = "eur" })
	oneTime("wrong_currency", true, http.StatusNoContent)
	checkout("gems-2400")
	oneTime("wrong_amount", true, http.StatusNoContent, func(f *fixture) { f.PaidAmount++ })
	wallet(0)

	checkout("beacon-monthly")
	changes <- func() { fixtures["price_beacon"].InvoicedPrice = "price_portal_switch" }
	send("invoice.paid", map[string]any{"id": "in_beacon"}, true, http.StatusNoContent)
	access("", true)
	wallet(0)
	if pool != nil {
		var count int
		require.NoError(t, pool.QueryRow(ctx, `SELECT count(*) FROM economy_payment_exceptions WHERE player_uuid=$1`, testPlayer).Scan(&count))
		require.Equal(t, 3, count)
		var expected, actual string
		require.NoError(t, pool.QueryRow(ctx, `SELECT expected->>'Currency', observed->>'Currency'
			FROM economy_payment_exceptions WHERE payment_id='pi_wrong_currency'`).Scan(&expected, &actual))
		require.Equal(t, "usd", expected)
		require.Equal(t, "eur", actual)
		require.NoError(t, pool.QueryRow(ctx, `SELECT expected->>'StripePrice', observed->>'StripePrice'
			FROM economy_payment_exceptions WHERE payment_id='in_beacon'`).Scan(&expected, &actual))
		require.Equal(t, "price_beacon", expected)
		require.Equal(t, "price_portal_switch", actual)
	}
	changes <- func() { fixtures["price_beacon"].InvoicedPrice = "price_beacon" }
	send("invoice.paid", map[string]any{"id": "in_beacon"}, true, http.StatusNoContent)
	send("invoice.payment_succeeded", map[string]any{"id": "in_beacon"}, true, http.StatusNoContent)
	access("beacon", true)
	wallet(250)
	changes <- func() { fixtures["price_beacon"].Refund = 799; fixtures["price_beacon"].SubStatus = "canceled" }
	send("charge.refunded", map[string]any{"payment_intent": "pi_beacon"}, true, http.StatusNoContent)
	access("", true)
	wallet(0)
}
