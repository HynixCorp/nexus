package billing

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

const mockStripeKey = "sk_test_nexusfixture"

type mockCheckout struct {
	form url.Values
	key  string
	url  string
}

// stripeMock forwards every API call to the official mock for schema validation.
// The local state supplies the relationships and mutations the mock omits.
type stripeMock struct {
	server                   *httptest.Server
	mu                       sync.Mutex
	products, prices, lookup map[string]map[string]any
	checkouts                map[string]mockCheckout
	reads                    map[string]any
	calls                    map[string]int
	loseNextPriceResponse    bool
}

func stripeMockURL(t *testing.T) string {
	t.Helper()
	endpoint := os.Getenv("NEXUS_TEST_STRIPE_MOCK_URL")
	if endpoint == "" {
		t.Skip("NEXUS_TEST_STRIPE_MOCK_URL is not set")
	}
	return endpoint
}

func newStripeMock(t *testing.T, endpoint string) *stripeMock {
	t.Helper()
	m := &stripeMock{
		products: map[string]map[string]any{}, prices: map[string]map[string]any{}, lookup: map[string]map[string]any{},
		checkouts: map[string]mockCheckout{}, reads: map[string]any{}, calls: map[string]int{},
	}
	client := &http.Client{
		Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	m.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, err := io.ReadAll(r.Body)
		if !assert.NoError(t, err) {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		mockBody := data
		if r.Method == http.MethodPost && r.URL.Path == "/v1/checkout/sessions" {
			form, err := url.ParseQuery(string(data))
			if !assert.NoError(t, err) {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			// This public Basil parameter is absent from stripe-mock's request schema.
			assert.Equal(t, []string{"card"}, form["payment_method_types[0]"])
			form.Del("payment_method_types[0]")
			mockBody = []byte(form.Encode())
		}
		req, err := http.NewRequestWithContext(r.Context(), r.Method, strings.TrimRight(endpoint, "/")+r.URL.RequestURI(), bytes.NewReader(mockBody))
		if !assert.NoError(t, err) {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		req.Header = r.Header.Clone()
		resp, err := client.Do(req)
		if !assert.NoError(t, err) {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			body, _ := io.ReadAll(resp.Body)
			t.Errorf("stripe-mock rejected %s %s: HTTP %d %s", r.Method, r.URL, resp.StatusCode, body)
			w.WriteHeader(resp.StatusCode)
			return
		}
		var wire map[string]any
		if !assert.NoError(t, json.NewDecoder(resp.Body).Decode(&wire)) {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		if r.Method == http.MethodPost {
			r.Body = io.NopCloser(bytes.NewReader(data))
		}
		if !assert.NoError(t, r.ParseForm()) {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		m.mu.Lock()
		defer m.mu.Unlock()
		m.calls[r.Method+" "+r.URL.Path]++
		status, out := m.response(t, r, wire)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		assert.NoError(t, json.NewEncoder(w).Encode(out))
	}))
	t.Cleanup(m.server.Close)
	return m
}

func (m *stripeMock) response(t *testing.T, r *http.Request, wire map[string]any) (int, any) {
	path := strings.TrimPrefix(r.URL.Path, "/v1/")
	key := r.Header.Get("Idempotency-Key")
	if r.Method == http.MethodPost {
		switch path {
		case "products":
			id := r.Form.Get("id")
			assert.Equal(t, id, wire["id"])
			assert.Equal(t, "nexus-bootstrap-"+id, key)
			wire["metadata"] = map[string]string{"nexus_economy_product": r.Form.Get("metadata[nexus_economy_product]")}
			m.products[id] = wire
		case "prices":
			lookup := r.Form.Get("lookup_key")
			assert.Equal(t, "nexus-bootstrap-"+lookup, key)
			if r.Form.Get("recurring[interval]") == "" {
				// The mock's hardcoded Price is recurring even for a one-time creation call.
				wire["recurring"] = nil
				wire["type"] = "one_time"
			}
			id, _ := wire["id"].(string)
			m.prices[id], m.lookup[lookup] = wire, wire
			if m.loseNextPriceResponse {
				m.loseNextPriceResponse = false
				return http.StatusInternalServerError, nil
			}
		case "checkout/sessions":
			assert.NotEmpty(t, wire["id"])
			address, _ := wire["url"].(string)
			m.checkouts[r.Form.Get("metadata[nexus_economy_product]")] = mockCheckout{form: r.PostForm, key: key, url: address}
		case "customers":
			assert.Equal(t, testPlayer, r.Form.Get("metadata[nexus_player]"))
			assert.Equal(t, "nexus-customer-"+testPlayer, key)
		default:
			t.Errorf("unexpected Stripe mock POST %s", path)
			return http.StatusBadRequest, nil
		}
		return http.StatusOK, wire
	}

	kind, id, _ := strings.Cut(path, "/")
	switch kind {
	case "products":
		if product := m.products[id]; product != nil {
			return http.StatusOK, product
		}
		return http.StatusNotFound, nil
	case "prices":
		if id != "" {
			if price := m.prices[id]; price != nil {
				return http.StatusOK, price
			}
			return http.StatusNotFound, nil
		}
		list := []map[string]any{}
		if price := m.lookup[r.Form.Get("lookup_keys[]")]; price != nil && (price["active"] == true) == (r.Form.Get("active") == "true") {
			list = append(list, price)
		}
		return http.StatusOK, map[string]any{"data": list}
	default:
		if out, ok := m.reads[r.URL.RequestURI()]; ok {
			return http.StatusOK, out
		}
		t.Errorf("missing provider fixture for %s", r.URL)
		return http.StatusBadRequest, nil
	}
}

func (m *stripeMock) count(method, path string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.calls[method+" /v1/"+path]
}

func TestStripeMockBootstrap(t *testing.T) {
	mock := newStripeMock(t, stripeMockURL(t))
	config, err := economy.LoadConfig("")
	require.NoError(t, err)
	mock.mu.Lock()
	mock.loseNextPriceResponse = true
	mock.mu.Unlock()
	first, err := BootstrapEconomyStripe(t.Context(), config, mockStripeKey, mock.server.URL)
	require.NoError(t, err)
	require.Len(t, first, 8)
	for _, id := range []string{
		"gems-500", "gems-1100", "gems-2400",
		"lantern-monthly", "lantern-lifetime", "beacon-monthly", "beacon-lifetime", "season-1-premium",
	} {
		require.True(t, validStripeID(first[id], "price_"), id)
	}
	require.Equal(t, 8, mock.count(http.MethodPost, "products"))
	require.Equal(t, 8, mock.count(http.MethodPost, "prices"))

	second, err := BootstrapEconomyStripe(t.Context(), config, mockStripeKey, mock.server.URL)
	require.NoError(t, err)
	require.Equal(t, first, second)
	require.Equal(t, 8, mock.count(http.MethodPost, "products"))
	require.Equal(t, 8, mock.count(http.MethodPost, "prices"))

	mock.mu.Lock()
	mock.prices[first["lantern-monthly"]]["active"] = false
	mock.mu.Unlock()
	_, err = BootstrapEconomyStripe(t.Context(), config, mockStripeKey, mock.server.URL)
	require.EqualError(t, err, "lantern-monthly price: managed Stripe price must be active and match the catalog terms")
	require.Equal(t, 8, mock.count(http.MethodPost, "prices"))
}
