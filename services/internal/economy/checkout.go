package economy

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// CheckoutProvider creates hosted Stripe sessions using immutable order terms.
type CheckoutProvider interface {
	CheckoutEconomy(context.Context, CheckoutOrder) (string, error)
}

// CheckoutOrder describes a reserved cash purchase and its referral snapshot.
type CheckoutOrder struct {
	ID, Player, Product, StripePrice, CreatorCode, Currency string
	AmountMinor, PackGems, MonthlyGems, CreatorBPS          int64
	RankID, SeasonID                                        string
	Monthly                                                 bool
	ExpiresAt                                               time.Time
}

// UseCheckout enables cash purchases through the billing adapter.
func (s *Service) UseCheckout(provider CheckoutProvider) { s.checkout = provider }

// Payment is a provider-verified payment and its current refund/dispute state.
type Payment struct {
	ID, OrderID, Player, Product, StripePrice, Currency, SubscriptionID string
	Amount, Refunded, Disputed                                          int64
	PaidAt, PeriodStart, PeriodEnd                                      time.Time
	SubscriptionEnded                                                   bool
}

func (s *rpc) CreateEconomyCheckout(ctx context.Context, req *connect.Request[v1.CreateEconomyCheckoutRequest]) (*connect.Response[v1.CreateEconomyCheckoutResponse], error) {
	player, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	address, err := s.createCheckout(ctx, player, req.Msg.ProductId, req.Msg.IdempotencyKey)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.CreateEconomyCheckoutResponse{CheckoutUrl: address}), nil
}

func (s *Service) createCheckout(ctx context.Context, player, productID, key string) (string, error) {
	if !keyPattern.MatchString(key) || !idPattern.MatchString(productID) {
		return "", errInvalid
	}
	if s.checkout == nil {
		return "", errDisabled
	}
	id := uuid.NewSHA1(uuid.NameSpaceURL, []byte("nexus:checkout:"+player+":"+key)).String()
	var order CheckoutOrder
	var address string
	err := s.store.transact(ctx, []string{player}, func(tx transaction) error {
		var err error
		order, err = once(tx, player, orderKey(id), productID, func() (CheckoutOrder, error) {
			return s.reserveCheckout(tx, id, player, productID)
		})
		if err != nil {
			return err
		}
		op, err := tx.operation(player, "checkout-url:"+id)
		if err == nil && op.Fingerprint != "" {
			err = json.Unmarshal(op.Receipt, &address)
		}
		return err
	})
	if err != nil {
		return "", err
	}
	if !order.ExpiresAt.After(s.now()) {
		return "", errUnavailable
	}
	if address != "" {
		return address, nil
	}
	if order.ExpiresAt.Sub(s.now()) <= 31*time.Minute {
		return "", errUnavailable
	}
	address, err = s.checkout.CheckoutEconomy(ctx, order)
	if err != nil {
		return "", err
	}
	err = s.store.transact(ctx, []string{player}, func(tx transaction) error {
		_, err := once(tx, player, "checkout-url:"+id, id, func() (string, error) { return address, nil })
		return err
	})
	return address, err
}

func orderKey(id string) string { return "checkout-order:" + id }

func (s *Service) reserveCheckout(tx transaction, id, player, productID string) (CheckoutOrder, error) {
	order := CheckoutOrder{ID: id, Player: player, Product: productID}
	p := s.config.byID[productID]
	if p == nil {
		return order, errMissing
	}
	money := p.GetPrice().GetRealMoney()
	now := s.now()
	order.StripePrice = s.config.StripePrices[productID]
	if !available(p, now) || money == nil || order.StripePrice == "" {
		return order, errUnavailable
	}
	a := tx.account(player)
	if !s.requirements(a, p, now) {
		return order, errRequirements
	}
	order.Currency, order.AmountMinor = money.Currency, money.AmountMinor
	order.PackGems, order.Monthly = p.PackGems, p.Price.MonthlySubscription
	order.RankID, order.MonthlyGems, order.SeasonID = p.GetSupporter().GetRankId(), p.GetSupporter().GetMonthlyGems(), p.SeasonId
	order.ExpiresAt = now.Add(2 * time.Hour).Truncate(time.Second)
	if group := checkoutGroup(order); group != "" {
		if a.Pending[group].ExpiresAt.After(now) {
			return order, errUnavailable
		}
		for _, grant := range a.Entitlements {
			if active(grant, now) && (order.RankID != "" && grant.RankID == order.RankID ||
				order.SeasonID != "" && grant.SeasonID == order.SeasonID) {
				return order, errAlreadyOwned
			}
		}
	}
	if creator := s.config.Creators[a.CreatorCode]; creator.PlayerUUID != "" && creator.PlayerUUID != player {
		order.CreatorCode, order.CreatorBPS = a.CreatorCode, creator.BasisPoints
	}
	if group := checkoutGroup(order); group != "" {
		a.Pending[group] = order
	}
	return order, nil
}

func checkoutGroup(order CheckoutOrder) string {
	if order.RankID != "" {
		return "rank:" + order.RankID
	}
	if order.SeasonID != "" {
		return "season:" + order.SeasonID
	}
	return ""
}

// ReconcilePayment records provider state and reconciles grants and commission under
// the same wallet lock. The provider must serialize authoritative reads per payer.
func (s *Service) ReconcilePayment(ctx context.Context, pay Payment) error {
	if !validUUID(pay.Player) || !validUUID(pay.OrderID) || !keyPattern.MatchString(pay.ID) ||
		pay.Amount < 1 || pay.Amount > maxAmount || pay.Refunded < 0 || pay.Disputed < 0 ||
		pay.Refunded > pay.Amount || pay.Disputed > pay.Amount || pay.PaidAt.IsZero() {
		return errInvalid
	}
	return s.store.transact(ctx, []string{pay.Player}, func(tx transaction) error {
		op, err := tx.operation(pay.Player, orderKey(pay.OrderID))
		if err != nil {
			return err
		}
		if op.Fingerprint == "" {
			return fmt.Errorf("Stripe payment %s references a missing order", pay.ID)
		}
		var order CheckoutOrder
		if err := json.Unmarshal(op.Receipt, &order); err != nil {
			return err
		}
		if pay.Amount != order.AmountMinor || pay.Currency != order.Currency || pay.Product != order.Product ||
			pay.StripePrice != "" && pay.StripePrice != order.StripePrice ||
			order.Monthly != (pay.SubscriptionID != "") ||
			order.Monthly && (pay.PeriodStart.IsZero() || !pay.PeriodEnd.After(pay.PeriodStart)) {
			return fmt.Errorf("Stripe payment %s differs from the reserved order", pay.ID)
		}
		var id string
		if order.Monthly {
			id = uuid.NewSHA1(uuid.NameSpaceURL, []byte("nexus:stripe:invoice:"+pay.ID)).String()
		} else {
			id = order.ID
		}
		p, err := tx.purchase(id, pay.Player)
		if err != nil {
			return err
		}
		fresh := p == nil
		if fresh {
			p = &purchase{
				EconomyPurchase: &v1.EconomyPurchase{
					Id: id, ProductId: order.Product, PlayerUuid: pay.Player, RecipientUuid: pay.Player,
					RealMoney:   &v1.EconomyMoney{Currency: pay.Currency, AmountMinor: pay.Amount},
					PurchasedAt: timestamppb.New(pay.PaidAt),
				},
				CreatorCode: order.CreatorCode, CreatorBPS: order.CreatorBPS, RankID: order.RankID,
				SeasonID: order.SeasonID, PackGems: order.PackGems, Expires: pay.PeriodEnd,
				SubscriptionID: pay.SubscriptionID, ProviderPayment: pay.ID,
			}
		} else if p.ProviderPayment != pay.ID {
			return fmt.Errorf("Stripe sent multiple payments for order %s", order.ID)
		}
		return s.reconcilePurchase(tx, pay, order, p, fresh)
	})
}

func (s *Service) reconcilePurchase(tx transaction, pay Payment, order CheckoutOrder, p *purchase, fresh bool) error {
	a := tx.account(pay.Player)
	if group := checkoutGroup(order); a.Pending[group].ID == order.ID {
		delete(a.Pending, group)
	}
	now := s.now()
	oldRefund := p.RefundedMinor
	loss := min(pay.Amount, pay.Refunded+pay.Disputed)
	oldReversed := p.Reversed
	oldStipend := p.StipendGems
	p.RefundedMinor = loss
	p.Reversed = loss == pay.Amount || pay.Disputed > 0
	grant := entitlement{RankID: p.RankID, SeasonID: p.SeasonID, Expires: p.Expires, SubscriptionID: p.SubscriptionID}
	_, hadGrant := a.Entitlements[p.Id]
	if p.RankID != "" || p.SeasonID != "" {
		if active(grant, now) && !p.Reversed && !pay.SubscriptionEnded {
			a.Entitlements[p.Id] = grant
		} else {
			delete(a.Entitlements, p.Id)
		}
	}
	_, hasGrant := a.Entitlements[p.Id]
	if hasGrant != hadGrant {
		if err := s.changeEntitlements(tx, pay.Player, now); err != nil {
			return err
		}
	}
	if p.PackGems > 0 {
		packLoss := p.PackGems * loss / pay.Amount
		if pay.Disputed > 0 {
			packLoss = p.PackGems
		}
		if fresh {
			if err := s.paymentBalance(tx, pay.Player, p.Id, "Purchased gem pack", p.PackGems-packLoss, now); err != nil {
				return err
			}
			p.ClawedGems = packLoss
		}
		if err := s.clawback(tx, pay.Player, p.Id, packLoss-p.ClawedGems, now); err != nil {
			return err
		}
		p.ClawedGems = packLoss
	}
	if hasGrant && p.RankID != "" && (fresh || oldReversed) && p.StipendGems == 0 {
		period := pay.PeriodStart
		if period.IsZero() {
			period = pay.PaidAt
		}
		credited, err := s.stipend(tx, pay.Player, period, order.MonthlyGems, p.Id)
		if err != nil {
			return err
		}
		p.StipendGems = credited
	}
	if oldStipend > 0 && oldReversed != p.Reversed {
		delta := oldStipend
		if !p.Reversed {
			delta = -delta
		}
		if err := s.clawback(tx, pay.Player, p.Id, delta, now); err != nil {
			return err
		}
	}
	if err := tx.savePurchase(p); err != nil {
		return err
	}
	if fresh || oldRefund != loss {
		return s.updateAttribution(tx, p, pay.Amount, oldRefund, loss, now, fresh)
	}
	return nil
}

func (s *Service) paymentBalance(tx transaction, player, id, reason string, delta int64, now time.Time) error {
	return s.changeBalance(tx, journalEntry{Player: player, Key: "stripe:" + id, Actor: "stripe", Reason: reason, Gems: delta, At: now})
}

func (s *Service) clawback(tx transaction, player, id string, delta int64, now time.Time) error {
	if delta == 0 {
		return nil
	}
	if delta < 0 {
		return s.paymentBalance(tx, player, id, "Restore previously reversed gems", -delta, now)
	}
	a := tx.account(player)
	debit := min(delta, a.Gems)
	debt := delta - debit
	reason := "Reverse purchased gems"
	if debt > 0 {
		if debt > math.MaxInt64-a.GemDebt {
			return errLimit
		}
		a.GemDebt += debt
		reason = fmt.Sprintf("Reverse purchased gems, %d gems outstanding for review", debt)
	}
	return s.paymentBalance(tx, player, id, reason, -debit, now)
}

func (s *Service) updateAttribution(tx transaction, p *purchase, amount, previous, loss int64, now time.Time, fresh bool) error {
	if p.CreatorCode == "" {
		return nil
	}
	payout := (amount - loss) * p.CreatorBPS / 10_000
	delta := attribution{
		PurchaseID: p.Id, Code: p.CreatorCode, Currency: p.RealMoney.Currency,
		Refunded: loss - previous, Payout: payout - p.CreatorPayout, At: now,
	}
	if fresh {
		delta.Gross = amount
	}
	p.CreatorPayout = payout
	if err := tx.savePurchase(p); err != nil {
		return err
	}
	return tx.attribute(delta)
}

// EndSubscription revokes the active grants of an ended subscription. Earlier
// paid purchases stay in history, and a resumed paid invoice can restore access.
func (s *Service) EndSubscription(ctx context.Context, player, subscription string) error {
	if !validUUID(player) || !strings.HasPrefix(subscription, "sub_") {
		return errInvalid
	}
	return s.store.transact(ctx, []string{player}, func(tx transaction) error {
		a := tx.account(player)
		changed := false
		for id, grant := range a.Entitlements {
			if grant.SubscriptionID == subscription {
				delete(a.Entitlements, id)
				changed = true
			}
		}
		if changed {
			return s.changeEntitlements(tx, player, s.now())
		}
		return nil
	})
}
