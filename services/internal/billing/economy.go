package billing

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/google/uuid"
)

const economyOrder = "nexus_economy_order"

type economyReconciler interface {
	ReconcilePayment(context.Context, economy.Payment) error
	EndSubscription(context.Context, string, string) error
}

var stripeObjectID = regexp.MustCompile(`^[a-z]+_[A-Za-z0-9_]{1,120}$`)

func validStripeID(id, prefix string) bool {
	return strings.HasPrefix(id, prefix) && stripeObjectID.MatchString(id)
}

type stripePrice struct {
	ID         string `json:"id"`
	Product    string `json:"product"`
	LookupKey  string `json:"lookup_key"`
	Active     bool   `json:"active"`
	Currency   string `json:"currency"`
	UnitAmount int64  `json:"unit_amount"`
	Recurring  *struct {
		Interval string `json:"interval"`
		Count    int    `json:"interval_count"`
		Usage    string `json:"usage_type"`
	} `json:"recurring"`
}

func (p stripePrice) matches(currency string, amount int64, monthly bool) bool {
	return p.Active && p.Currency == currency && p.UnitAmount == amount && monthly == (p.Recurring != nil) &&
		(!monthly || p.Recurring.Interval == "month" && p.Recurring.Count == 1 && p.Recurring.Usage == "licensed")
}

// CheckoutEconomy starts a hosted session using a reserved economy order.
func (s *Stripe) CheckoutEconomy(ctx context.Context, order economy.CheckoutOrder) (address string, err error) {
	if !validStripeID(order.StripePrice, "price_") {
		return "", errors.New("invalid economy Stripe price ID")
	}
	customer, err := s.ensureCustomer(ctx, order.Player)
	if err != nil {
		return "", err
	}
	var price stripePrice
	if err := s.request(ctx, "/v1/prices/"+order.StripePrice, nil, "", &price); err != nil {
		return "", err
	}
	if !price.matches(order.Currency, order.AmountMinor, order.Monthly) {
		return "", errors.New("economy catalog price differs from the Stripe Price")
	}
	mode, child := "payment", "payment_intent_data"
	if order.Monthly {
		mode, child = "subscription", "subscription_data"
	}
	form := url.Values{
		"mode": {mode}, "customer": {customer}, "client_reference_id": {order.Player},
		"line_items[0][price]": {order.StripePrice}, "line_items[0][quantity]": {"1"},
		"payment_method_types[0]":   {"card"},
		"adaptive_pricing[enabled]": {"false"}, "automatic_tax[enabled]": {"false"},
		"allow_promotion_codes": {"false"},
		"success_url":           {s.config.Origin + "/store?checkout=complete"}, "cancel_url": {s.config.Origin + "/store"},
		"expires_at": {strconv.FormatInt(order.ExpiresAt.Unix(), 10)},
	}
	for key, value := range map[string]string{
		"nexus_player": order.Player, economyOrder: order.ID, "nexus_economy_product": order.Product,
		"nexus_economy_price": order.StripePrice, "nexus_creator_code": order.CreatorCode,
	} {
		if value != "" {
			form.Set("metadata["+key+"]", value)
			form.Set(child+"[metadata]["+key+"]", value)
		}
	}
	var result stripeObject
	if err := s.request(ctx, "/v1/checkout/sessions", form, "nexus-economy-"+order.ID, &result); err != nil {
		return "", err
	}
	return hostedURL(result.URL)
}

func hostedURL(address string) (string, error) {
	target, err := url.Parse(address)
	if err != nil || target.Scheme != "https" || target.Hostname() == "" || target.User != nil {
		return "", errors.New("Stripe did not return a usable hosted URL")
	}
	return target.String(), nil
}

func (s *Stripe) ensureCustomer(ctx context.Context, player string) (string, error) {
	id, err := uuid.Parse(player)
	if err != nil || id.String() != player || id == uuid.Nil {
		return "", errors.New("invalid billing player")
	}
	var customer string
	err = s.store.WithAccount(ctx, player, func(account Account) error {
		customer = account.Customer()
		if customer != "" {
			return nil
		}
		var created stripeObject
		form := url.Values{"metadata[nexus_player]": {player}}
		if err := s.request(ctx, "/v1/customers", form, "nexus-customer-"+player, &created); err != nil {
			return err
		}
		if !validStripeID(created.ID, "cus_") {
			return errors.New("Stripe did not return a customer")
		}
		customer = created.ID
		return account.SetCustomer(customer)
	})
	return customer, err
}

type paidInvoice struct {
	stripeObject
	StatusTransitions struct {
		PaidAt int64 `json:"paid_at"`
	} `json:"status_transitions"`
	Parent struct {
		Subscription struct {
			ID       string            `json:"subscription"`
			Metadata map[string]string `json:"metadata"`
		} `json:"subscription_details"`
	} `json:"parent"`
	Lines struct {
		HasMore bool `json:"has_more"`
		Data    []struct {
			Pricing struct {
				PriceDetails struct {
					Price string `json:"price"`
				} `json:"price_details"`
			} `json:"pricing"`
			Period struct {
				Start int64 `json:"start"`
				End   int64 `json:"end"`
			} `json:"period"`
		} `json:"data"`
	} `json:"lines"`
}

func buyer(meta map[string]string) (string, bool) {
	id, err := uuid.Parse(meta["nexus_player"])
	return id.String(), err == nil && id != uuid.Nil && id.String() == meta["nexus_player"] && meta[economyOrder] != ""
}

// economyWebhook routes signed events, then fetches authoritative Stripe
// state while holding the same per-customer lock as hosting reconciliation.
func (s *Stripe) economyWebhook(ctx context.Context, kind string, object stripeObject) error {
	if s.config.Economy == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	switch kind {
	case "checkout.session.completed", "checkout.session.async_payment_succeeded":
		if object.Metadata[economyOrder] == "" || object.PaymentStatus == "unpaid" {
			return nil
		}
		if object.Subscription != "" {
			return s.syncSubscription(ctx, object.Subscription, object.Customer, object.Metadata)
		}
		return s.syncIntent(ctx, object.PaymentIntent, object.Metadata, false)
	case "customer.subscription.created", "customer.subscription.updated", "customer.subscription.deleted",
		"customer.subscription.paused", "customer.subscription.resumed":
		return s.syncSubscription(ctx, object.ID, object.Customer, object.Metadata)
	case "invoice.paid", "invoice.payment_succeeded":
		return s.syncInvoice(ctx, object.ID)
	case "charge.refunded", "charge.dispute.created", "charge.dispute.updated", "charge.dispute.closed",
		"refund.created", "refund.updated", "refund.failed":
		return s.syncIntent(ctx, object.PaymentIntent, object.Metadata, true)
	default:
		return nil
	}
}

func paymentContext(ctx context.Context, account Account) context.Context {
	if postgres, ok := account.(*postgresAccount); ok {
		return economy.WithBillingTransaction(ctx, postgres.tx)
	}
	return ctx
}

func (s *Stripe) syncSubscription(ctx context.Context, id, customer string, metadata map[string]string) error {
	player, ok := buyer(metadata)
	if !ok || !validStripeID(id, "sub_") || !validStripeID(customer, "cus_") {
		return nil
	}
	return s.store.WithAccount(ctx, player, func(account Account) error {
		if account.Customer() != customer {
			return nil
		}
		sub, err := s.subscriptionObject(ctx, id, customer, player)
		if err != nil {
			return err
		}
		if subscriptionEnded(sub.Status) {
			return s.config.Economy.EndSubscription(paymentContext(ctx, account), player, id)
		}
		if paused(sub) {
			return s.config.Economy.EndSubscription(paymentContext(ctx, account), player, id)
		}
		if validStripeID(sub.LatestInvoice, "in_") {
			return s.reconcileInvoice(paymentContext(ctx, account), sub.LatestInvoice, customer, player)
		}
		return nil
	})
}

func paused(subscription stripeObject) bool {
	return len(subscription.PauseCollection) > 0 && string(subscription.PauseCollection) != "null"
}

func subscriptionEnded(status string) bool {
	switch status {
	case "active", "past_due":
		return false
	default:
		return true
	}
}

func (s *Stripe) subscriptionObject(ctx context.Context, id, customer, player string) (stripeObject, error) {
	var sub stripeObject
	if err := s.request(ctx, "/v1/subscriptions/"+id, nil, "", &sub); err != nil {
		return sub, err
	}
	if owner, ok := buyer(sub.Metadata); !ok || owner != player || sub.Customer != customer || sub.ID != id {
		return sub, errors.New("Stripe subscription owner did not match")
	}
	return sub, nil
}

func (s *Stripe) syncInvoice(ctx context.Context, id string) error {
	if !validStripeID(id, "in_") {
		return nil
	}
	var invoice paidInvoice
	if err := s.request(ctx, "/v1/invoices/"+id, nil, "", &invoice); err != nil {
		return err
	}
	player, ok := buyer(invoice.Parent.Subscription.Metadata)
	if !ok || !validStripeID(invoice.Customer, "cus_") {
		return nil
	}
	return s.store.WithAccount(ctx, player, func(account Account) error {
		if account.Customer() != invoice.Customer {
			return nil
		}
		return s.reconcileInvoice(paymentContext(ctx, account), id, invoice.Customer, player)
	})
}

func (s *Stripe) reconcileInvoice(ctx context.Context, id, customer, player string) error {
	var invoice paidInvoice
	if err := s.request(ctx, "/v1/invoices/"+id, nil, "", &invoice); err != nil {
		return err
	}
	meta := invoice.Parent.Subscription.Metadata
	subID := invoice.Parent.Subscription.ID
	if owner, ok := buyer(meta); !ok || owner != player || invoice.Customer != customer ||
		invoice.Status != "paid" || invoice.AmountPaid < 1 || !validStripeID(subID, "sub_") {
		return nil
	}
	sub, err := s.subscriptionObject(ctx, subID, customer, player)
	if err != nil {
		return err
	}
	lines := invoice.Lines.Data
	observed := economy.Payment{
		ID: id, OrderID: meta[economyOrder], Player: player, Product: meta["nexus_economy_product"],
		Currency: invoice.Currency, Amount: invoice.AmountPaid, SubscriptionID: subID,
		PaidAt:            time.Unix(max(invoice.StatusTransitions.PaidAt, invoice.Created), 0),
		SubscriptionEnded: subscriptionEnded(sub.Status) || paused(sub),
	}
	if len(lines) == 1 {
		observed.StripePrice = lines[0].Pricing.PriceDetails.Price
		period := lines[0].Period
		if period.Start > 0 && period.End > period.Start {
			observed.PeriodStart, observed.PeriodEnd = time.Unix(period.Start, 0), time.Unix(period.End, 0)
		}
	}
	review := func(reason string) error {
		observed.ReviewReason = reason
		return s.config.Economy.ReconcilePayment(ctx, observed)
	}
	if sub.Metadata[economyOrder] != meta[economyOrder] {
		return review("subscription order differs from the invoice")
	}
	if invoice.Lines.HasMore || len(lines) != 1 || observed.StripePrice != meta["nexus_economy_price"] {
		return review("invoice does not contain one matching supporter price")
	}
	links, err := s.invoicePayments(ctx, url.Values{"invoice": {id}, "status": {"paid"}})
	if errors.Is(err, errMultipleInvoicePayments) {
		return review(err.Error())
	}
	if err != nil {
		return err
	}
	if len(links) != 1 || links[0].AmountPaid != invoice.AmountPaid || !validStripeID(links[0].Payment.Intent, "pi_") {
		return review("invoice does not have one PaymentIntent for its paid total")
	}
	pay, err := s.paymentState(ctx, links[0].Payment.Intent, customer, meta)
	if err != nil {
		return err
	}
	if pay.Amount != invoice.AmountPaid || pay.Currency != invoice.Currency {
		return review("PaymentIntent amount or currency differs from the invoice")
	}
	pay.ID, pay.SubscriptionID = id, subID
	pay.StripePrice = observed.StripePrice
	pay.PeriodStart, pay.PeriodEnd = observed.PeriodStart, observed.PeriodEnd
	pay.SubscriptionEnded = observed.SubscriptionEnded
	return s.config.Economy.ReconcilePayment(ctx, pay)
}

type invoicePayment struct {
	Invoice    string `json:"invoice"`
	AmountPaid int64  `json:"amount_paid"`
	Payment    struct {
		Intent string `json:"payment_intent"`
	} `json:"payment"`
}

var errMultipleInvoicePayments = errors.New("invoice has multiple paid payment links")

func (s *Stripe) invoicePayments(ctx context.Context, params url.Values) ([]invoicePayment, error) {
	params.Set("limit", "2")
	var list struct {
		Data    []invoicePayment `json:"data"`
		HasMore bool             `json:"has_more"`
	}
	if err := s.request(ctx, "/v1/invoice_payments?"+params.Encode(), nil, "", &list); err != nil {
		return nil, err
	}
	if list.HasMore || len(list.Data) > 1 {
		return nil, errMultipleInvoicePayments
	}
	return list.Data, nil
}

func (s *Stripe) syncIntent(ctx context.Context, id string, metadata map[string]string, findInvoice bool) error {
	if !validStripeID(id, "pi_") {
		return nil
	}
	var intent stripeObject
	if err := s.request(ctx, "/v1/payment_intents/"+id, nil, "", &intent); err != nil {
		return err
	}
	player, ok := buyer(intent.Metadata)
	if !ok {
		if !findInvoice {
			return nil
		}
		links, err := s.invoicePayments(ctx, url.Values{
			"payment[type]": {"payment_intent"}, "payment[payment_intent]": {id}, "status": {"paid"},
		})
		if err != nil || len(links) == 0 {
			return err
		}
		return s.syncInvoice(ctx, links[0].Invoice)
	}
	if !validStripeID(intent.Customer, "cus_") || metadata[economyOrder] != "" && metadata[economyOrder] != intent.Metadata[economyOrder] {
		return errors.New("Stripe payment owner or order did not match")
	}
	return s.store.WithAccount(ctx, player, func(account Account) error {
		if account.Customer() != intent.Customer {
			return nil
		}
		pay, err := s.paymentState(ctx, id, intent.Customer, intent.Metadata)
		if err != nil {
			return err
		}
		return s.config.Economy.ReconcilePayment(paymentContext(ctx, account), pay)
	})
}

func (s *Stripe) paymentState(ctx context.Context, id, customer string, metadata map[string]string) (economy.Payment, error) {
	var intent, charge stripeObject
	if err := s.request(ctx, "/v1/payment_intents/"+id, nil, "", &intent); err != nil {
		return economy.Payment{}, err
	}
	if intent.Customer != customer || intent.Status != "succeeded" || intent.ID != id || !validStripeID(intent.LatestCharge, "ch_") {
		return economy.Payment{}, fmt.Errorf("Stripe PaymentIntent %s did not contain a successful charge", id)
	}
	if err := s.request(ctx, "/v1/charges/"+intent.LatestCharge, nil, "", &charge); err != nil {
		return economy.Payment{}, err
	}
	if (intent.Metadata[economyOrder] != "" && (metadata[economyOrder] != intent.Metadata[economyOrder] ||
		metadata["nexus_player"] != intent.Metadata["nexus_player"])) || charge.PaymentIntent != id ||
		charge.Customer != customer || charge.Created <= 0 {
		return economy.Payment{}, errors.New("Stripe charge did not match the PaymentIntent")
	}
	pay := economy.Payment{
		ID: id, OrderID: metadata[economyOrder], Player: metadata["nexus_player"], Product: metadata["nexus_economy_product"],
		StripePrice: metadata["nexus_economy_price"], Currency: charge.Currency, Amount: charge.Amount,
		Refunded: charge.AmountRefunded, PaidAt: time.Unix(charge.Created, 0),
	}
	if charge.Amount != intent.AmountReceived || charge.Currency != intent.Currency {
		pay.ReviewReason = "charge amount or currency differs from the PaymentIntent"
	}
	if charge.Disputed {
		disputes, err := s.list(ctx, "/v1/disputes", url.Values{"charge": {intent.LatestCharge}})
		if err != nil {
			return economy.Payment{}, err
		}
		for _, dispute := range disputes {
			switch dispute.Status {
			case "needs_response", "under_review", "lost":
				pay.Disputed = min(pay.Amount, pay.Disputed+dispute.Amount)
			}
		}
	}
	return pay, nil
}
