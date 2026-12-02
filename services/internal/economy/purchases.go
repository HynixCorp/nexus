package economy

import (
	"context"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type virtualPurchase struct {
	Payer, Recipient, Product, Key string
	Currency                       v1.EconomyCurrency
	Expected                       *v1.EconomyProduct `json:",omitempty"`
}

func (s *Service) purchaseVirtual(ctx context.Context, req virtualPurchase) (*v1.EconomyPurchase, *v1.EconomyWallet, error) {
	if !keyPattern.MatchString(req.Key) || !idPattern.MatchString(req.Product) || req.Currency != coins && req.Currency != gems {
		return nil, nil, errInvalid
	}
	var p *v1.EconomyPurchase
	var wallet *v1.EconomyWallet
	now := s.now()
	windows, err := s.seasonalAvailability(ctx, now)
	if err != nil {
		return nil, nil, err
	}
	err = s.transactRecovery(ctx, []string{req.Payer, req.Recipient}, func(tx transaction) error {
		key := "purchase:" + req.Key
		id, err := once(tx, req.Payer, key, req, func() (string, error) {
			if !seasonallyOpen(windows, s.config.byID[req.Product]) {
				return "", errUnavailable
			}
			return s.applyVirtualPurchase(tx, req, key, now)
		})
		if err != nil {
			return err
		}
		record, err := tx.purchase(id, req.Payer)
		if err != nil {
			return err
		}
		p, wallet = record.EconomyPurchase, s.wallet(req.Payer, tx.account(req.Payer))
		return nil
	})
	return p, wallet, err
}

func (s *Service) applyVirtualPurchase(tx transaction, req virtualPurchase, key string, now time.Time) (string, error) {
	p := s.config.byID[req.Product]
	if p == nil {
		return "", errMissing
	}
	if req.Expected != nil && !proto.Equal(req.Expected, p) {
		return "", errStaleQuote
	}
	if !available(p, now) || req.Payer != req.Recipient && !p.Giftable {
		return "", errUnavailable
	}
	a := tx.account(req.Recipient)
	if !s.requirements(a, p, now) {
		return "", errRequirements
	}
	e := journalEntry{Player: req.Payer, Key: key, Actor: req.Payer, Reason: "Purchase " + p.Id, At: now}
	var cost int64
	if req.Currency == coins {
		if tx.account(req.Payer).CoinDebt > 0 {
			return "", errFunds
		}
		cost = p.Price.Coins
		e.Coins = -cost
	} else {
		if tx.account(req.Payer).GemDebt > 0 {
			return "", errFunds
		}
		cost = p.Price.Gems
		e.Gems = -cost
	}
	if cost == 0 {
		return "", errUnavailable
	}
	id, err := uuid.NewV7()
	if err != nil {
		return "", err
	}
	record := &purchase{EconomyPurchase: &v1.EconomyPurchase{
		Id: id.String(), ProductId: p.Id, PlayerUuid: req.Payer, RecipientUuid: req.Recipient,
		Currency: req.Currency, Amount: cost, PurchasedAt: timestamppb.New(now),
	}}
	switch p.Kind {
	case cosmetic, bundle:
		if err := s.buyItems(tx, req.Recipient, p, record.Id, now); err != nil {
			return "", err
		}
	case pass, rank:
		record.SeasonID = p.SeasonId
		record.RankID = p.GetSupporter().GetRankId()
		group := checkoutGroup(CheckoutOrder{RankID: record.RankID, SeasonID: record.SeasonID})
		if a.Pending[group].ExpiresAt.After(now) {
			return "", errUnavailable
		}
		for _, grant := range a.Entitlements {
			if active(grant, now) && (record.SeasonID != "" && grant.SeasonID == record.SeasonID ||
				record.RankID != "" && grant.RankID == record.RankID && grant.Expires.IsZero()) {
				return "", errAlreadyOwned
			}
		}
		a.Entitlements[record.Id] = entitlement{RankID: record.RankID, SeasonID: record.SeasonID}
		if err := s.changeEntitlements(tx, req.Recipient, now); err != nil {
			return "", err
		}
	default:
		return "", errUnavailable
	}
	if req.Payer != req.Recipient {
		e.Reason = "Gift " + p.Id + " to " + req.Recipient
		if err := tx.journal(journalEntry{Player: req.Recipient, Key: key, Actor: req.Payer, Reason: "Gift received: " + p.Id, At: now}); err != nil {
			return "", err
		}
	}
	if err := s.changeBalance(tx, e); err != nil {
		return "", err
	}
	if err := tx.savePurchase(record); err != nil {
		return "", err
	}
	if err := s.reconcilePremiumRewards(tx, record, now); err != nil {
		return "", err
	}
	if record.RankID != "" {
		if err := s.grantLifetimeStipend(tx, req.Payer, now); err != nil {
			return "", err
		}
	}
	return record.Id, nil
}

func (s *Service) buyItems(tx transaction, recipient string, p *v1.EconomyProduct, source string, now time.Time) error {
	a := tx.account(recipient)
	ids := p.ItemIds
	if p.Kind == cosmetic {
		ids = []string{p.Id}
	}
	acquired := false
	for _, id := range ids {
		item := s.config.byID[id]
		if !s.requirements(a, item, now) {
			return errRequirements
		}
		if _, owns := a.Items[id]; !owns {
			acquired = true
		}
	}
	if !acquired {
		return errAlreadyOwned
	}
	for _, id := range ids {
		addItem(a, s.config.byID[id], source, now)
	}
	return tx.emit(LoadoutSubject, recipient)
}
