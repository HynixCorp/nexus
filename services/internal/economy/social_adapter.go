package economy

import (
	"context"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// ActiveSupporters returns the effective supporter entitlement (if any) for
// each requested player at the supplied time. Callers pass canonical UUIDs.
func (s *Service) ActiveSupporters(ctx context.Context, players []string, at time.Time) (map[string]*v1.EconomyEntitlements, error) {
	accounts, err := s.store.readSupporters(ctx, players)
	if err != nil {
		return nil, err
	}
	results := make(map[string]*v1.EconomyEntitlements)
	for id, a := range accounts {
		entitlement := s.entitlements(id, a, at)
		if entitlement.Supporter != nil {
			results[id] = entitlement
		}
	}
	return results, nil
}

// ActiveSupporterRank reads the currently effective supporter tier for an
// in-process service. An empty rank means no active entitlement.
func (s *Service) ActiveSupporterRank(ctx context.Context, id string) (string, error) {
	if !validUUID(id) {
		return "", errInvalid
	}
	account, err := s.store.read(ctx, id)
	if err != nil {
		return "", err
	}
	rank, _ := s.supporter(account, s.now())
	return rank, nil
}

// ExtraSavedKitLayouts reads the convenience slots from the current supporter entitlements.
func (s *Service) ExtraSavedKitLayouts(ctx context.Context, id string) (int32, error) {
	rank, err := s.ActiveSupporterRank(ctx, id)
	return s.config.ranks[rank].GetExtraSavedKitLayouts(), err
}
