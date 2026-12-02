package economy

import (
	"context"
	"time"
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

func (s *Service) seasonalAvailability(ctx context.Context, at time.Time) (map[string]bool, error) {
	if s.seasonalCatalog == nil {
		return nil, nil
	}
	return s.seasonalCatalog(ctx, at)
}

func seasonallyOpen(windows map[string]bool, id string) bool {
	open, restricted := windows[id]
	return !restricted || open
}
