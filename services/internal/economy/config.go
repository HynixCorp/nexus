package economy

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"os"
	"regexp"
	"slices"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"sigs.k8s.io/yaml"
)

const (
	coins     = v1.EconomyCurrency_ECONOMY_CURRENCY_COINS
	gems      = v1.EconomyCurrency_ECONOMY_CURRENCY_GEMS
	cosmetic  = v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_COSMETIC
	bundle    = v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_BUNDLE
	rank      = v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_SUPPORTER_RANK
	pass      = v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_BATTLE_PASS
	pack      = v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_GEM_PACK
	maxAmount = 1_000_000_000
)

var (
	idPattern          = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)
	currencyPattern    = regexp.MustCompile(`^[a-z]{3}$`)
	stripePricePattern = regexp.MustCompile(`^price_[A-Za-z0-9_]+$`)
	slots              = strings.Fields("kill_effect death_effect victory projectile_trail walk_trail cage chat_color title pet gadget emote")
)

//go:embed default.yaml
var defaultConfig []byte

// MatchReward describes base and win rewards for a completed match.
type MatchReward struct {
	Participation  int64 `json:"participation"`
	Win            int64 `json:"win"`
	MinimumSeconds int64 `json:"minimumSeconds"`
}

// Creator identifies a configured referral recipient and net commission rate.
type Creator struct {
	PlayerUUID  string `json:"playerUuid"`
	BasisPoints int64  `json:"basisPoints"`
}

// Config holds immutable economy settings.
type Config struct {
	DailyCoinCap int64                  `json:"dailyCoinCap"`
	MatchRewards map[string]MatchReward `json:"matchRewards"`
	RankOrder    []string               `json:"rankOrder"`
	Creators     map[string]Creator     `json:"creators"`
	StripePrices map[string]string      `json:"stripePrices"`
	products     []*v1.EconomyProduct
	byID         map[string]*v1.EconomyProduct
	ranks        map[string]*v1.SupporterPerks
}

// LoadConfig reads a strict YAML document or the embedded defaults when path is empty.
func LoadConfig(path string) (Config, error) {
	raw := defaultConfig
	if path != "" {
		var err error
		raw, err = os.ReadFile(path)
		if err != nil {
			return Config{}, err
		}
	}
	return parseConfig(raw)
}

// CashOffer contains the catalog terms needed to configure a Stripe Price.
type CashOffer struct {
	ID, Name, Currency string
	AmountMinor        int64
	Monthly            bool
}

// CashOffers returns the cash products in catalog order, including scheduled offers.
func (c Config) CashOffers() []CashOffer {
	var offers []CashOffer
	for _, product := range c.products {
		price := product.GetPrice()
		if money := price.GetRealMoney(); money != nil {
			offers = append(offers, CashOffer{
				ID: product.Id, Name: product.DisplayName, Currency: money.Currency,
				AmountMinor: money.AmountMinor, Monthly: price.MonthlySubscription,
			})
		}
	}
	return offers
}

func parseConfig(raw []byte) (Config, error) {
	var data struct {
		Config
		Products []json.RawMessage `json:"products"`
	}
	if err := yaml.UnmarshalStrict(raw, &data); err != nil {
		return Config{}, err
	}
	c := data.Config
	c.byID = make(map[string]*v1.EconomyProduct)
	c.ranks = make(map[string]*v1.SupporterPerks)
	if c.DailyCoinCap < 1 || c.DailyCoinCap > maxAmount || len(c.MatchRewards) == 0 || len(data.Products) == 0 {
		return c, fmt.Errorf("dailyCoinCap, matchRewards and products are required")
	}
	for game, reward := range c.MatchRewards {
		if !idPattern.MatchString(game) || reward.Participation < 0 || reward.Participation > maxAmount ||
			reward.Win < 0 || reward.Win > maxAmount || reward.MinimumSeconds < 0 {
			return c, fmt.Errorf("invalid match reward for %q", game)
		}
	}
	for _, encoded := range data.Products {
		p := new(v1.EconomyProduct)
		if err := protojson.Unmarshal(encoded, p); err != nil {
			return c, err
		}
		if c.byID[p.Id] != nil || !validProduct(p) {
			return c, fmt.Errorf("invalid or duplicate product %q", p.Id)
		}
		c.byID[p.Id] = p
		c.products = append(c.products, p)
		if perk := p.Supporter; perk != nil {
			if previous := c.ranks[perk.RankId]; previous != nil && previous.String() != perk.String() {
				return c, fmt.Errorf("supporter perks differ across products for rank %q", perk.RankId)
			}
			c.ranks[perk.RankId] = perk
		}
	}
	ranks := make(map[string]bool)
	for _, id := range c.RankOrder {
		if c.ranks[id] == nil || ranks[id] {
			return c, fmt.Errorf("invalid or duplicate rankOrder entry %q", id)
		}
		ranks[id] = true
	}
	if len(c.ranks) != len(ranks) {
		return c, fmt.Errorf("rankOrder must include every supporter rank")
	}
	for _, p := range c.products {
		requirements := p.GetRequirements()
		if id := requirements.GetSupporterRankId(); id != "" && c.ranks[id] == nil {
			return c, fmt.Errorf("product %q requires an unknown supporter rank %q", p.Id, id)
		}
		for _, ids := range [][]string{p.ItemIds, requirements.GetOwnedItemIds()} {
			seen := make(map[string]bool)
			for _, id := range ids {
				if c.byID[id].GetKind() != cosmetic || id == p.Id || seen[id] {
					return c, fmt.Errorf("product %q refers to an invalid cosmetic %q", p.Id, id)
				}
				seen[id] = true
			}
		}
	}
	prices := make(map[string]bool)
	for id, price := range c.StripePrices {
		if !stripePricePattern.MatchString(price) || c.byID[id].GetPrice().GetRealMoney() == nil || prices[price] {
			return c, fmt.Errorf("invalid or duplicate Stripe price for %q", id)
		}
		prices[price] = true
	}
	for code, creator := range c.Creators {
		if !idPattern.MatchString(code) || !validUUID(creator.PlayerUUID) || creator.BasisPoints < 1 || creator.BasisPoints > 10_000 {
			return c, fmt.Errorf("invalid creator %q", code)
		}
	}
	return c, nil
}

func validProduct(p *v1.EconomyProduct) bool {
	price := p.GetPrice()
	money := price.GetRealMoney()
	if !idPattern.MatchString(p.Id) || strings.TrimSpace(p.DisplayName) == "" || price == nil ||
		price.Coins < 0 || price.Coins > maxAmount || price.Gems < 0 || price.Gems > maxAmount ||
		price.Coins == 0 && price.Gems == 0 && money == nil ||
		money != nil && (!currencyPattern.MatchString(money.Currency) || money.AmountMinor <= 0 || money.AmountMinor > maxAmount) ||
		price.MonthlySubscription && (p.Kind != rank || money == nil || price.Gems != 0 || price.Coins != 0) ||
		p.AvailableFrom != nil && !p.AvailableFrom.IsValid() || p.AvailableUntil != nil && !p.AvailableUntil.IsValid() ||
		p.AvailableFrom != nil && p.AvailableUntil != nil && !p.AvailableFrom.AsTime().Before(p.AvailableUntil.AsTime()) {
		return false
	}
	if p.Kind != cosmetic && (p.Slot != "" || p.Rarity != 0) || p.Kind != bundle && len(p.ItemIds) != 0 ||
		p.Kind != rank && p.Supporter != nil || p.Kind != pass && p.SeasonId != "" || p.Kind != pack && p.PackGems != 0 ||
		p.Giftable && (p.Kind != cosmetic && p.Kind != bundle || price.Coins == 0 && price.Gems == 0) {
		return false
	}
	switch p.Kind {
	case cosmetic:
		return money == nil && slices.Contains(slots, p.Slot) && p.Rarity >= 1 && p.Rarity <= 5
	case bundle:
		return money == nil && len(p.ItemIds) > 0
	case rank:
		perks := p.Supporter
		return price.Coins == 0 && perks != nil && idPattern.MatchString(perks.RankId) && perks.DisplayName != "" &&
			perks.MonthlyGems >= 0 && perks.MonthlyGems <= maxAmount && perks.ExtraPrivateGameSlots >= 0 && perks.ExtraSavedKitLayouts >= 0
	case pass:
		return price.Coins == 0 && idPattern.MatchString(p.SeasonId)
	case pack:
		return money != nil && price.Coins == 0 && price.Gems == 0 && p.PackGems > 0 && p.PackGems <= maxAmount
	}
	return false
}

func available(p *v1.EconomyProduct, now time.Time) bool {
	return (p.AvailableFrom == nil || !now.Before(p.AvailableFrom.AsTime())) &&
		(p.AvailableUntil == nil || now.Before(p.AvailableUntil.AsTime()))
}
