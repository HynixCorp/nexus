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
	return s.entitlements(id, account, s.now()).GetSupporter().GetRankId(), nil
}
