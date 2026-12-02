package billing

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
)

// StripeConfig configures hosted subscription Checkout and the signed webhook.
type StripeConfig struct {
	Enabled             bool
	SecretKey           string
	WebhookSecret       string
	PlusPrice, ProPrice string
	Origin              string
	APIURL              string
	Client              *http.Client
	Logger              *slog.Logger
	Economy             economyReconciler
}

// StripeConfigFromEnv reads Stripe settings. Origin must equal the dashboard origin.
func StripeConfigFromEnv(origin string) (StripeConfig, error) {
	enabled := os.Getenv("NEXUS_STRIPE_ENABLED")
	config := StripeConfig{
		Origin: origin, SecretKey: os.Getenv("NEXUS_STRIPE_SECRET_KEY"),
		WebhookSecret: os.Getenv("NEXUS_STRIPE_WEBHOOK_SECRET"),
		PlusPrice:     os.Getenv("NEXUS_STRIPE_PLUS_PRICE_ID"), ProPrice: os.Getenv("NEXUS_STRIPE_PRO_PRICE_ID"),
	}
	if enabled == "" {
		return config, nil
	}
	var err error
	config.Enabled, err = strconv.ParseBool(enabled)
	return config, err
}

// Stripe implements hosted Checkout and subscription reconciliation via Stripe's API.
type Stripe struct {
	config StripeConfig
	store  Store
	client *http.Client
	now    func() time.Time
	live   bool
}

// NewStripe constructs the adapter or returns nil when the feature is disabled.
func NewStripe(config StripeConfig, store Store) (Payments, error) {
	if !config.Enabled {
		return nil, nil
	}
	if store == nil || config.SecretKey == "" || !strings.HasPrefix(config.WebhookSecret, "whsec_") ||
		!strings.HasPrefix(config.PlusPrice, "price_") || !strings.HasPrefix(config.ProPrice, "price_") || config.PlusPrice == config.ProPrice {
		return nil, errors.New("Stripe requires a store, API key, webhook secret and two distinct recurring Price IDs")
	}
	origin, err := url.Parse(config.Origin)
	if err != nil || origin.Hostname() == "" || origin.User != nil ||
		config.Origin != origin.Scheme+"://"+origin.Host ||
		(origin.Scheme != "https" && origin.Scheme != "http") {
		return nil, errors.New("Stripe requires a dashboard origin")
	}
	if config.Logger == nil {
		config.Logger = slog.Default()
	}
	if config.APIURL == "" {
		config.APIURL = "https://api.stripe.com"
	}
	client := http.Client{Timeout: 8 * time.Second}
	if config.Client != nil {
		client = *config.Client
	}
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &Stripe{
		config: config, store: store, client: &client, now: time.Now,
		live: strings.HasPrefix(config.SecretKey, "sk_live_") || strings.HasPrefix(config.SecretKey, "rk_live_"),
	}, nil
}

type stripeObject struct {
	PaymentStatus   string            `json:"payment_status"`
	ID              string            `json:"id"`
	URL             string            `json:"url"`
	Customer        string            `json:"customer"`
	Status          string            `json:"status"`
	Metadata        map[string]string `json:"metadata"`
	PaymentIntent   string            `json:"payment_intent"`
	Subscription    string            `json:"subscription"`
	LatestInvoice   string            `json:"latest_invoice"`
	LatestCharge    string            `json:"latest_charge"`
	Currency        string            `json:"currency"`
	Amount          int64             `json:"amount"`
	AmountRefunded  int64             `json:"amount_refunded"`
	AmountPaid      int64             `json:"amount_paid"`
	AmountReceived  int64             `json:"amount_received"`
	Created         int64             `json:"created"`
	Disputed        bool              `json:"disputed"`
	PauseCollection json.RawMessage   `json:"pause_collection"`
	Items           struct {
		Data []struct {
			Price struct {
				ID string `json:"id"`
			} `json:"price"`
		} `json:"data"`
	} `json:"items"`
}

type stripeList struct {
	Data    []stripeObject `json:"data"`
	HasMore bool           `json:"has_more"`
}

// Checkout reuses open sessions and sends existing subscribers to Stripe's portal.
func (s *Stripe) Checkout(ctx context.Context, player, plan string) (address string, err error) {
	if id, parseErr := uuid.Parse(player); parseErr != nil || id.String() != player || id == uuid.Nil {
		return "", errors.New("invalid billing player")
	}
	price := s.config.PlusPrice
	switch plan {
	case "pro":
		price = s.config.ProPrice
	case "plus", "manage":
	default:
		return "", errors.New("invalid billing plan")
	}
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	customer, err := s.ensureCustomer(ctx, player)
	if err != nil {
		return "", err
	}
	err = s.store.WithAccount(ctx, player, func(Account) error {
		_, existing, err := s.subscription(ctx, customer, player)
		if err != nil {
			return err
		}
		var result stripeObject
		if existing || plan == "manage" {
			err = s.request(ctx, "/v1/billing_portal/sessions", url.Values{
				"customer": {customer}, "return_url": {s.config.Origin + "/plans"},
			}, "", &result)
		} else {
			result, err = s.checkoutSession(ctx, customer, player, plan, price)
		}
		if err != nil {
			return err
		}
		checkoutURL, err := url.Parse(result.URL)
		if err != nil || checkoutURL.Scheme != "https" || checkoutURL.Hostname() == "" || checkoutURL.User != nil {
			return errors.New("Stripe did not return a usable checkout URL")
		}
		address = checkoutURL.String()
		return nil
	})
	if err != nil {
		s.config.Logger.WarnContext(ctx, "Stripe checkout failed", "error", err)
	}
	return address, err
}

func (s *Stripe) checkoutSession(ctx context.Context, customer, player, plan, price string) (stripeObject, error) {
	var result stripeObject
	open, err := s.list(ctx, "/v1/checkout/sessions", url.Values{"customer": {customer}, "status": {"open"}})
	if err != nil {
		return result, err
	}
	for _, pending := range open {
		if pending.Metadata["nexus_player"] != player || pending.Metadata[economyOrder] != "" {
			continue
		}
		if pending.Metadata["nexus_plan"] != plan {
			return result, errPendingCheckout
		}
		return pending, nil
	}

	// Bucket retries to a stable key and expiry. The customer lock and open-session
	// lookup cover ordinary resubmission and retries across bucket boundaries.
	period := 5 * time.Minute
	window := s.now().Truncate(period)
	form := url.Values{
		"mode": {"subscription"}, "customer": {customer}, "client_reference_id": {player},
		"line_items[0][price]": {price}, "line_items[0][quantity]": {"1"},
		"metadata[nexus_player]": {player}, "metadata[nexus_plan]": {plan},
		"subscription_data[metadata][nexus_player]": {player},
		"success_url": {s.config.Origin + "/plans?checkout=complete"},
		"cancel_url":  {s.config.Origin + "/plans?checkout=canceled"},
		"expires_at":  {strconv.FormatInt(window.Add(40*time.Minute).Unix(), 10)},
	}
	key := sha256.Sum256([]byte(customer + ":" + price + ":" + strconv.FormatInt(window.Unix(), 10)))
	err = s.request(ctx, "/v1/checkout/sessions", form, "nexus-checkout-"+hex.EncodeToString(key[:]), &result)
	return result, err
}

func (s *Stripe) subscription(ctx context.Context, customer, player string) (plan string, existing bool, err error) {
	subscriptions, err := s.list(ctx, "/v1/subscriptions", url.Values{"customer": {customer}, "status": {"all"}})
	if err != nil {
		return "", false, err
	}
	plan = "free"
	for _, sub := range subscriptions {
		if sub.Customer != customer || sub.Metadata["nexus_player"] != player || sub.Metadata[economyOrder] != "" ||
			sub.Status == "canceled" || sub.Status == "incomplete_expired" {
			continue
		}
		existing = true
		if sub.Status != "active" && sub.Status != "trialing" {
			continue
		}
		for _, item := range sub.Items.Data {
			if item.Price.ID == s.config.ProPrice {
				return "pro", true, nil
			}
			if item.Price.ID == s.config.PlusPrice {
				plan = "plus"
			}
		}
	}
	return plan, existing, nil
}

func (s *Stripe) list(ctx context.Context, path string, params url.Values) ([]stripeObject, error) {
	params.Set("limit", "100")
	var objects []stripeObject
	for {
		var list stripeList
		if err := s.request(ctx, path+"?"+params.Encode(), nil, "", &list); err != nil {
			return nil, err
		}
		objects = append(objects, list.Data...)
		if !list.HasMore {
			return objects, nil
		}
		if len(list.Data) == 0 || list.Data[len(list.Data)-1].ID == "" || list.Data[len(list.Data)-1].ID == params.Get("starting_after") {
			return nil, errors.New("Stripe returned an invalid pagination cursor")
		}
		params.Set("starting_after", list.Data[len(list.Data)-1].ID)
	}
}

type stripeHTTPError int

func (e stripeHTTPError) Error() string { return fmt.Sprintf("Stripe responded with HTTP %d", e) }

func (s *Stripe) request(ctx context.Context, path string, form url.Values, idempotencyKey string, out any) error {
	method := http.MethodGet
	var body io.Reader
	if form != nil {
		method = http.MethodPost
		body = strings.NewReader(form.Encode())
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(s.config.APIURL, "/")+path, body)
	if err != nil {
		return err
	}
	req.SetBasicAuth(s.config.SecretKey, "")
	req.Header.Set("Stripe-Version", "2025-04-30.basil")
	if form != nil {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	if idempotencyKey != "" {
		req.Header.Set("Idempotency-Key", idempotencyKey)
	}
	resp, err := s.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return stripeHTTPError(resp.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 2<<20)).Decode(out)
}
