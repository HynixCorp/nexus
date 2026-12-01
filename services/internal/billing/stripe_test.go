package billing

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

const testPlayer = "ccba4472-4195-4d74-9b56-39c692e4acf5"
const testCustomer = "cus_nexus"
const testSecret = "whsec_test"
const subscription = `{"id":"sub_nexus","customer":"cus_nexus","status":"active",
	"metadata":{"nexus_player":"` + testPlayer + `"},"items":{"data":[{"price":{"id":"price_pro"}}]}}`

var (
	lowerSubscription   = strings.Replace(subscription, "price_pro", "price_plus", 1)
	pausedSubscription  = strings.Replace(subscription, `"status":"active"`, `"status":"paused"`, 1)
	pastDueSubscription = strings.Replace(subscription, `"status":"active"`, `"status":"past_due"`, 1)
)

type testStore struct {
	mu             sync.Mutex
	customer, plan string
	updateError    error
}

func (s *testStore) WithAccount(_ context.Context, player string, run func(Account) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if player != testPlayer {
		return fmt.Errorf("unexpected billing player %q", player)
	}
	return run(s)
}

func (s *testStore) Customer() string { return s.customer }
func (s *testStore) SetCustomer(id string) error {
	s.customer = id
	return nil
}
func (s *testStore) SetPlan(plan string) error {
	if s.updateError != nil {
		return s.updateError
	}
	s.plan = plan
	return nil
}

func fakeAdapter(t *testing.T, store Store, fake http.HandlerFunc) *Stripe {
	t.Helper()
	server := httptest.NewServer(fake)
	t.Cleanup(server.Close)
	adapter, err := NewStripe(StripeConfig{
		Enabled: true, Origin: "https://nexus.test", APIURL: server.URL, SecretKey: "sk_test_secret",
		WebhookSecret: testSecret, ProPrice: "price_pro", PlusPrice: "price_plus",
	}, store)
	if err != nil {
		t.Fatal(err)
	}
	return adapter.(*Stripe)
}

func TestCheckout(t *testing.T) {
	const hosted = "https://checkout.stripe.com/c/pay/cs_nexus"
	const portal = "https://billing.stripe.com/p/session"
	for _, tc := range []struct {
		name, wanted, pending, subscriptions, expectURL string
		wantCustomer, wantCreate, wantPortal, wantError bool
	}{
		{name: "first subscription", wanted: "plus", expectURL: hosted, wantCreate: true, wantCustomer: true},
		{name: "reuse pending", wanted: "pro", pending: "pro", expectURL: hosted},
		{name: "avoid conflicting checkout", wanted: "pro", pending: "plus", wantError: true},
		{name: "manage active subscription", wanted: "plus", subscriptions: subscription, expectURL: portal, wantPortal: true},
		{name: "return to customer portal", wanted: "manage", expectURL: portal, wantPortal: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store := &testStore{customer: testCustomer}
			if tc.wantCustomer {
				store.customer = ""
			}
			requests := make(chan string, 12)
			stripe := fakeAdapter(t, store, func(w http.ResponseWriter, r *http.Request) {
				requests <- r.Method + " " + r.URL.Path
				if key, _, ok := r.BasicAuth(); !ok || key != "sk_test_secret" || r.Header.Get("Stripe-Version") == "" {
					t.Error("missing Stripe API authorization or version")
				}
				switch r.Method + " " + r.URL.Path {
				case "POST /v1/customers":
					if r.FormValue("metadata[nexus_player]") != testPlayer || r.Header.Get("Idempotency-Key") == "" {
						t.Error("missing customer identity or idempotency")
					}
					fmt.Fprint(w, `{"id":"`+testCustomer+`"}`)
				case "GET /v1/subscriptions":
					if r.URL.Query().Get("customer") != testCustomer || r.URL.Query().Get("status") != "all" {
						t.Error("subscription lookup is not scoped to the customer")
					}
					fmt.Fprint(w, `{"data":[`+tc.subscriptions+`]}`)
				case "GET /v1/checkout/sessions":
					if r.URL.Query().Get("status") != "open" || r.URL.Query().Get("customer") != testCustomer {
						t.Error("checkout lookup is not scoped to open sessions for the customer")
					}
					if tc.pending == "" {
						fmt.Fprint(w, `{"data":[]}`)
					} else {
						fmt.Fprintf(w, `{"data":[{"url":%q,"metadata":{"nexus_player":%q,"nexus_plan":%q}}]}`, hosted, testPlayer, tc.pending)
					}
				case "POST /v1/checkout/sessions":
					if r.FormValue("mode") != "subscription" || r.FormValue("customer") != testCustomer ||
						r.FormValue("line_items[0][price]") != "price_"+tc.wanted ||
						r.FormValue("subscription_data[metadata][nexus_player]") != testPlayer ||
						r.FormValue("success_url") != "https://nexus.test/plans?checkout=complete" ||
						r.Header.Get("Idempotency-Key") == "" {
						t.Error("unexpected checkout request")
					}
					fmt.Fprintf(w, `{"url":%q}`, hosted)
				case "POST /v1/billing_portal/sessions":
					if r.FormValue("customer") != testCustomer || r.FormValue("return_url") != "https://nexus.test/plans" {
						t.Error("unexpected customer portal request")
					}
					fmt.Fprintf(w, `{"url":%q}`, portal)
				default:
					t.Errorf("unexpected Stripe endpoint %s", r.URL.Path)
					w.WriteHeader(http.StatusNotFound)
				}
			})
			actual, err := stripe.Checkout(t.Context(), testPlayer, tc.wanted)
			if actual != tc.expectURL || (err != nil) != tc.wantError || (tc.wantError && err != errPendingCheckout) {
				t.Fatalf("checkout result = %q, %v", actual, err)
			}
			close(requests)
			observed := make(map[string]int)
			for request := range requests {
				observed[request]++
			}
			for request, expected := range map[string]bool{
				"POST /v1/customers": tc.wantCustomer, "POST /v1/checkout/sessions": tc.wantCreate,
				"POST /v1/billing_portal/sessions": tc.wantPortal,
			} {
				if (observed[request] == 1) != expected {
					t.Errorf("unexpected count for %s: %d", request, observed[request])
				}
			}
			if store.customer != testCustomer || store.plan != "" {
				t.Fatalf("checkout should save only the customer (%+v)", store)
			}
		})
	}
}

func TestWebhook(t *testing.T) {
	for _, tc := range []struct {
		name, event, customer, current, expectedPlan string
		badSignature, stale, live, failedWrite       bool
		status                                       int
	}{
		{name: "apply latest confirmed plan", event: "checkout.session.completed", current: subscription, expectedPlan: "pro", status: 204},
		{name: "stale deleted event keeps current subscription", event: "customer.subscription.deleted", current: subscription, expectedPlan: "pro", status: 204},
		{name: "canceled subscription falls back to free", event: "customer.subscription.deleted", expectedPlan: "free", status: 204},
		{name: "downgrade to the lower price", event: "customer.subscription.updated", current: lowerSubscription, expectedPlan: "plus", status: 204},
		{name: "paused subscription falls back to free", event: "customer.subscription.paused", current: pausedSubscription, expectedPlan: "free", status: 204},
		{name: "past due subscription falls back to free", event: "customer.subscription.updated", current: pastDueSubscription, expectedPlan: "free", status: 204},
		{name: "bad signature", event: "customer.subscription.updated", badSignature: true, status: 400},
		{name: "signature too old", event: "customer.subscription.updated", stale: true, status: 400},
		{name: "live event on test endpoint", event: "customer.subscription.updated", live: true, status: 400},
		{name: "ignore unrelated event", event: "payment_intent.succeeded", status: 204},
		{name: "ignore a different Stripe customer", event: "customer.subscription.updated", customer: "cus_other", status: 204},
		{name: "retry after persistence error", event: "customer.subscription.updated", current: subscription, failedWrite: true, status: 503},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store := &testStore{customer: testCustomer}
			if tc.failedWrite {
				store.updateError = fmt.Errorf("temporary store error")
			}
			stripe := fakeAdapter(t, store, func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/v1/subscriptions" || r.URL.Query().Get("customer") != testCustomer ||
					(tc.expectedPlan == "" && !tc.failedWrite) {
					t.Errorf("unexpected reconciliation request %s", r.URL)
				}
				fmt.Fprint(w, `{"data":[`+tc.current+`]}`)
			})
			timestamp := time.Now().Truncate(time.Second)
			stripe.now = func() time.Time { return timestamp }
			signed := timestamp
			if tc.stale {
				signed = signed.Add(-10 * time.Minute)
			}
			customer := tc.customer
			if customer == "" {
				customer = testCustomer
			}
			body := fmt.Sprintf(`{"type":%q,"livemode":%t,"data":{"object":{"customer":%q,"metadata":{"nexus_player":%q,"nexus_plan":"plus"}}}}`,
				tc.event, tc.live, customer, testPlayer)
			mac := hmac.New(sha256.New, []byte(testSecret))
			fmt.Fprintf(mac, "%d.%s", signed.Unix(), body)
			signature := fmt.Sprintf("t=%d,v1=00,v1=%x", signed.Unix(), mac.Sum(nil))
			if tc.badSignature {
				body += " "
			}
			for range 2 {
				req := httptest.NewRequest(http.MethodPost, "/webhooks/stripe", strings.NewReader(body))
				req.Header.Set("Stripe-Signature", signature)
				w := httptest.NewRecorder()
				stripe.Webhook().ServeHTTP(w, req)
				if w.Code != tc.status || store.plan != tc.expectedPlan {
					t.Fatalf("webhook status and plan = %d, %q, want %d, %q", w.Code, store.plan, tc.status, tc.expectedPlan)
				}
			}
		})
	}
}
