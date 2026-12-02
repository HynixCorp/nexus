package economy

import "context"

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
