package controlplane

import (
	"context"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
)

// GuardEvidenceServer authorizes automatic cheating evidence for a player
// currently on an official fleet server or realm.
func (s *Service) GuardEvidenceServer(ctx context.Context, claims platform.Claims, target string) string {
	if !s.config.PaperModeration || claims.Role != "server" || !s.PlayerOnWorkload(claims, target) {
		return ""
	}
	cr, current := s.currentWorkloadServer(ctx, claims)
	if !current || cr == nil || cr.Spec.OwnerUUID != "" {
		return ""
	}
	if cr.Spec.Kind == api.KindMinigame && (cr.Spec.Fleet != "" ||
		cr.Annotations[managedAnnotation] == "true" && cr.Annotations[workload.OfficialRealmAnnotation] != "") ||
		officialPersistentRealm(cr) {
		return string(cr.Spec.Kind)
	}
	return ""
}
