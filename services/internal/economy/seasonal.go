package economy

import (
	"context"
	"math"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// UseSeasonalCatalog installs an additional availability window for catalog
// cosmetics. A missing product key leaves its configured availability intact.
func (s *Service) UseSeasonalCatalog(read func(context.Context, time.Time) (map[string]bool, error)) {
	s.seasonalCatalog = read
}

// CosmeticProducts checks that every ID names a fixed cosmetic in the catalog.
func (s *Service) CosmeticProducts(ids []string) bool {
	for _, id := range ids {
		p := s.config.byID[id]
		if p.GetKind() != cosmetic || p.GetPrice().GetRealMoney() != nil {
			return false
		}
	}
	return true
}

// CommunityPrizeCost values coin-only cosmetics at their catalog price.
func (s *Service) CommunityPrizeCost(ids []string) (int64, bool) {
	var cost int64
	for _, id := range ids {
		p := s.config.byID[id]
		price := p.GetPrice()
		if p.GetKind() != cosmetic || price.GetRealMoney() != nil || price.GetGems() != 0 ||
			price.GetCoins() <= 0 || price.GetCoins() > math.MaxInt64-cost {
			return 0, false
		}
		cost += price.GetCoins()
	}
	return cost, true
}

func (s *Service) seasonalAvailability(ctx context.Context, at time.Time) (map[string]bool, error) {
	if s.seasonalCatalog == nil {
		return nil, nil
	}
	return s.seasonalCatalog(ctx, at)
}

func seasonallyOpen(windows map[string]bool, p *v1.EconomyProduct) bool {
	closed := func(id string) bool {
		open, restricted := windows[id]
		return restricted && !open
	}
	return !closed(p.GetId()) && !slices.ContainsFunc(p.GetItemIds(), closed)
}
