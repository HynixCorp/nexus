package billing

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

var webhookRequests = promauto.NewCounterVec(prometheus.CounterOpts{Name: "nexus_billing_webhook_requests_total", Help: "Stripe webhook responses by HTTP status."}, []string{"code"})

func init() {
	for _, code := range []string{"204", "400", "405", "503"} {
		webhookRequests.WithLabelValues(code)
	}
}

const signatureTolerance = 5 * time.Minute

// Webhook verifies Stripe's signature and derives entitlements from current Stripe
// state. Reconciliation is safe for retried and out-of-order deliveries.
func (s *Stripe) Webhook() http.Handler {
	return promhttp.InstrumentHandlerCounter(webhookRequests, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			w.Header().Set("Allow", http.MethodPost)
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1<<20))
		if err != nil || !s.validSignature(r.Header.Get("Stripe-Signature"), body) {
			http.Error(w, "invalid webhook signature", http.StatusBadRequest)
			return
		}
		var event struct {
			Type     string `json:"type"`
			LiveMode bool   `json:"livemode"`
			Data     struct {
				Object stripeObject `json:"object"`
			} `json:"data"`
		}
		if err := json.Unmarshal(body, &event); err != nil || event.Type == "" || event.LiveMode != s.live {
			http.Error(w, "invalid webhook event", http.StatusBadRequest)
			return
		}
		if err := s.economyWebhook(r.Context(), event.Type, event.Data.Object); err != nil {
			s.config.Logger.ErrorContext(r.Context(), "Stripe economy reconciliation failed", "error", err)
			http.Error(w, "temporarily unavailable", http.StatusServiceUnavailable)
			return
		}
		if event.Data.Object.Metadata[economyOrder] != "" {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		switch event.Type {
		case "checkout.session.completed", "checkout.session.async_payment_succeeded",
			"customer.subscription.created", "customer.subscription.updated", "customer.subscription.deleted",
			"customer.subscription.paused", "customer.subscription.resumed":
			if err := s.reconcile(r.Context(), event.Data.Object); err != nil {
				s.config.Logger.ErrorContext(r.Context(), "Stripe plan reconciliation failed", "error", err)
				http.Error(w, "temporarily unavailable", http.StatusServiceUnavailable)
				return
			}
		}
		w.WriteHeader(http.StatusNoContent)
	}))
}

func (s *Stripe) reconcile(ctx context.Context, object stripeObject) error {
	player := object.Metadata["nexus_player"]
	id, err := uuid.Parse(player)
	if err != nil || id == uuid.Nil || id.String() != player || !strings.HasPrefix(object.Customer, "cus_") {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	return s.store.WithAccount(ctx, player, func(account Account) error {
		if account.Customer() != object.Customer {
			return nil
		}
		plan, _, err := s.subscription(ctx, object.Customer, player)
		if err != nil {
			return err
		}
		return account.SetPlan(plan)
	})
}

func (s *Stripe) validSignature(header string, body []byte) bool {
	var timestamp string
	var signatures []string
	for _, item := range strings.Split(header, ",") {
		key, value, _ := strings.Cut(strings.TrimSpace(item), "=")
		switch key {
		case "t":
			if timestamp != "" {
				return false
			}
			timestamp = value
		case "v1":
			signatures = append(signatures, value)
		}
	}
	seconds, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil || s.now().Sub(time.Unix(seconds, 0)).Abs() > signatureTolerance {
		return false
	}
	mac := hmac.New(sha256.New, []byte(s.config.WebhookSecret))
	fmt.Fprint(mac, timestamp, ".")
	mac.Write(body)
	expected := mac.Sum(nil)
	for _, signature := range signatures {
		actual, err := hex.DecodeString(signature)
		if err == nil && hmac.Equal(actual, expected) {
			return true
		}
	}
	return false
}
