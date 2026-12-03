package controlplane

import (
	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

// checkLobbyActor binds player-scoped requests to the proxy's current location.
// Party membership is checked separately against the stored party at enqueue.
func (s *Service) checkLobbyActor(claims platform.Claims, message any) error {
	var raw string
	switch msg := message.(type) {
	case interface{ GetActorUuid() string }:
		raw = msg.GetActorUuid()
	case interface{ GetPlayerUuid() string }:
		raw = msg.GetPlayerUuid()
	case *v1.InviteToPartyRequest:
		raw = msg.LeaderUuid
	case *v1.EnqueueRequest:
		if len(msg.Players) == 0 {
			return invalid("a queue leader is required")
		}
		raw = msg.Players[0].GetUuid()
	case *v1.GetProfileRequest:
		raw = msg.Uuid
	case *v1.GetStatsRequest:
		raw = msg.Uuid
	case interface{ GetViewerUuid() string }:
		raw = msg.GetViewerUuid()
		if raw == "" {
			return nil // An unfiltered workload directory read asserts no player identity.
		}
	default:
		return nil
	}
	id, err := playerID(raw)
	if err != nil {
		return err
	}
	if !s.PlayerOnWorkload(claims, id) {
		return rpcError(connect.CodePermissionDenied, "player is not on this lobby")
	}
	return nil
}
