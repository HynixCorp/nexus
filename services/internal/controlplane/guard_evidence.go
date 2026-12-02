package controlplane

import (
	"context"
	"strings"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
)

// GuardEvidenceServer authorizes automatic cheating evidence for a player
// currently on an official fleet server, tournament arena or realm.
func (s *Service) GuardEvidenceServer(ctx context.Context, claims platform.Claims, target string) string {
	if claims.Role != "server" || !s.PlayerOnWorkload(claims, target) {
		return ""
	}
	cr, current := s.currentWorkloadServer(ctx, claims)
	if current && officialGameWorkload(cr) && s.config.OfficialModeration {
		return string(cr.Spec.Kind)
	}
	return ""
}

func officialGameWorkload(cr *api.MinecraftServer) bool {
	return cr != nil && cr.Spec.OwnerUUID == "" &&
		(cr.Spec.Kind == api.KindMinigame && (cr.Spec.Fleet != "" || officialRealmMarker(cr) || tournamentArenaMarker(cr)) ||
			officialPersistentRealm(cr))
}

// The control plane already writes both markers when allocating an arena.
// Use the CR spec so existing arenas qualify without a metadata migration.
func tournamentArenaMarker(cr *api.MinecraftServer) bool {
	return cr.Annotations[managedAnnotation] == "true" &&
		strings.HasPrefix(cr.Name, "cup-") && cr.Spec.Settings[tournamentArenaSetting] == cr.Name
}

func officialRealmMarker(cr *api.MinecraftServer) bool {
	return cr.Annotations[managedAnnotation] == "true" && cr.Annotations[workload.OfficialRealmAnnotation] != ""
}

func (s *Service) moderationEnabled(cr *api.MinecraftServer) bool {
	return s.config.OfficialModeration && cr != nil &&
		(cr.Spec.Kind == api.KindLobby && cr.Spec.OwnerUUID == "" || officialGameWorkload(cr))
}

// AuthorizeModerationWorkload restricts Paper moderation to the current official workload.
// Hosted persistent worlds retain their existing punishment lookup scope.
func (s *Service) AuthorizeModerationWorkload(ctx context.Context, claims platform.Claims, procedure string) error {
	if claims.ServerUID == "" {
		return rpcError(connect.CodeUnauthenticated, "moderation requires a server-bound credential")
	}
	cr, current := s.currentWorkloadServer(ctx, claims)
	if !current {
		return rpcError(connect.CodeUnauthenticated, "service credential has no active MinecraftServer")
	}
	// Kubernetes-free fixtures may simulate a Paper server without a catalog entry.
	if s.moderationEnabled(cr) || cr == nil && s.unboundWorkloadTokens && s.config.OfficialModeration {
		return nil
	}
	if procedure == nexusv1connect.ModerationServiceGetActivePunishmentsProcedure &&
		cr != nil && cr.Spec.Kind == api.KindPersistent && cr.Spec.OwnerUUID != "" {
		return nil
	}
	return rpcError(connect.CodePermissionDenied, "workload credentials have no moderation scope for this action")
}
