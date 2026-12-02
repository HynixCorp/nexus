package billing

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"time"

	"github.com/HynixCorp/nexus/services/internal/economy"
)

var bootstrapKey = regexp.MustCompile(`^(sk|rk)_(test|live)_[A-Za-z0-9_]+$`)

// BootstrapEconomyStripe creates or reuses Products and Prices for the catalog's cash
// offers. Use the default Stripe endpoint by passing an empty apiURL.
func BootstrapEconomyStripe(ctx context.Context, config economy.Config, secretKey, apiURL string) (map[string]string, error) {
	if !bootstrapKey.MatchString(secretKey) {
		return nil, errors.New("a Stripe test or live secret key is required")
	}
	if apiURL == "" {
		apiURL = "https://api.stripe.com"
	}
	s := &Stripe{
		config: StripeConfig{SecretKey: secretKey, APIURL: apiURL},
		client: &http.Client{
			Timeout:       8 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}
	prices := make(map[string]string)
	for _, offer := range config.CashOffers() {
		productID := "prod_nexus_" + offer.ID
		if err := s.ensureEconomyProduct(ctx, productID, offer); err != nil {
			return nil, fmt.Errorf("%s product: %w", offer.ID, err)
		}
		price, err := s.ensureEconomyPrice(ctx, productID, offer)
		if err != nil {
			return nil, fmt.Errorf("%s price: %w", offer.ID, err)
		}
		prices[offer.ID] = price
	}
	return prices, nil
}

func (s *Stripe) ensureEconomyProduct(ctx context.Context, id string, offer economy.CashOffer) error {
	const metadataKey = "nexus_economy_product"
	var product struct {
		ID       string            `json:"id"`
		Active   bool              `json:"active"`
		Metadata map[string]string `json:"metadata"`
	}
	path := "/v1/products/" + id
	if err := s.request(ctx, path, nil, "", &product); err != nil {
		if !errors.Is(err, stripeHTTPError(http.StatusNotFound)) {
			return err
		}
		form := url.Values{
			"id": {id}, "name": {offer.Name}, "metadata[" + metadataKey + "]": {offer.ID},
		}
		if err := s.request(ctx, "/v1/products", form, "nexus-bootstrap-"+id, &product); err != nil {
			// Another invocation may have created the product after our read.
			if readErr := s.request(ctx, path, nil, "", &product); readErr != nil {
				return err
			}
		}
	}
	if product.ID != id || !product.Active || product.Metadata[metadataKey] != offer.ID {
		return errors.New("managed Stripe product must be active and match the catalog product")
	}
	return nil
}

func (s *Stripe) ensureEconomyPrice(ctx context.Context, productID string, offer economy.CashOffer) (string, error) {
	amount := strconv.FormatInt(offer.AmountMinor, 10)
	cadence := "once"
	if offer.Monthly {
		cadence = "monthly"
	}
	lookupKey := "nexus-economy-" + offer.ID + "-" + offer.Currency + "-" + amount + "-" + cadence
	price, err := s.findEconomyPrice(ctx, lookupKey)
	if err != nil {
		return "", err
	}
	if price == nil {
		created := new(stripePrice)
		form := url.Values{
			"product": {productID}, "currency": {offer.Currency}, "unit_amount": {amount}, "lookup_key": {lookupKey},
		}
		if offer.Monthly {
			form.Set("recurring[interval]", "month")
			form.Set("recurring[interval_count]", "1")
			form.Set("recurring[usage_type]", "licensed")
		}
		if err := s.request(ctx, "/v1/prices", form, "nexus-bootstrap-"+lookupKey, created); err != nil {
			// The lookup key also covers retries after Stripe expires idempotency keys.
			price, _ = s.findEconomyPrice(ctx, lookupKey)
			if price == nil {
				return "", err
			}
		} else {
			price = created
		}
	}
	if !validStripeID(price.ID, "price_") || price.Product != productID || price.LookupKey != lookupKey ||
		!price.matches(offer.Currency, offer.AmountMinor, offer.Monthly) {
		return "", errors.New("managed Stripe price must be active and match the catalog terms")
	}
	return price.ID, nil
}

func (s *Stripe) findEconomyPrice(ctx context.Context, lookupKey string) (*stripePrice, error) {
	for _, active := range []string{"true", "false"} {
		params := url.Values{"lookup_keys[]": {lookupKey}, "active": {active}, "limit": {"2"}}
		var list struct {
			Data    []stripePrice `json:"data"`
			HasMore bool          `json:"has_more"`
		}
		if err := s.request(ctx, "/v1/prices?"+params.Encode(), nil, "", &list); err != nil {
			return nil, err
		}
		if list.HasMore || len(list.Data) > 1 {
			return nil, errors.New("multiple Stripe prices share the managed lookup key")
		}
		if len(list.Data) == 1 {
			return &list.Data[0], nil
		}
	}
	return nil, nil
}
