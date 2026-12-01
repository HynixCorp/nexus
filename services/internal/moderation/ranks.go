package moderation

import (
	"context"
	"slices"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

// ProfileReader resolves durable player roles, including for offline players.
// The control-plane service implements it.
type ProfileReader interface {
	GetProfile(context.Context, *connect.Request[v1.GetProfileRequest]) (*connect.Response[v1.GetProfileResponse], error)
}

// rank orders moderation authority. Stored punishments keep their issuer's rank, so the
// numeric values are part of the schema and must not be reordered.
type rank int

const (
	// playerRank has no staff authority.
	playerRank rank = iota
	// moderatorRank is a "moderator" profile role, a direct moderator credential, or
	// a staff player the trusted proxy vouched for without a profile staff role.
	moderatorRank
	// adminRank is an "admin" profile role.
	adminRank
	// operatorRank is a direct admin service credential. It outranks every player.
	operatorRank
)

// playerRank reads the durable rank of a player. A player without a profile has none.
func (s *service) playerRank(ctx context.Context, id string) (rank, error) {
	reply, err := s.profiles.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: id}))
	if connect.CodeOf(err) == connect.CodeNotFound {
		return playerRank, nil
	}
	if ctxErr := ctx.Err(); ctxErr != nil {
		return playerRank, ctxErr
	}
	// Fail closed: without roles the hierarchy cannot be evaluated.
	if err != nil || reply == nil || reply.Msg.GetProfile().GetUuid() != id {
		s.log.WarnContext(ctx, "moderation profile lookup failed", "code", connect.CodeOf(err).String())
		return playerRank, rpcError(connect.CodeUnavailable, "player roles are unavailable")
	}
	roles := reply.Msg.Profile.Roles
	switch {
	case slices.Contains(roles, "admin"):
		return adminRank, nil
	case slices.Contains(roles, "moderator"):
		return moderatorRank, nil
	default:
		return playerRank, nil
	}
}

// actorRank resolves the authority of the caller. Direct credentials carry their own
// rank. A delegated proxy has already checked the staff player's command permission,
// so that player acts as at least a moderator and gains admin rank only from their profile.
func (s *service) actorRank(ctx context.Context) (rank, error) {
	id := caller(ctx)
	if id.actor == id.claims.Subject {
		if id.claims.Role == "admin" {
			return operatorRank, nil
		}
		return moderatorRank, nil
	}
	level, err := s.playerRank(ctx, id.actor)
	return max(level, moderatorRank), err
}

// outranked rejects a punishment whose target holds the actor's rank or a higher one.
func outranked(actor, target rank) error {
	if target >= actor {
		return rpcError(connect.CodePermissionDenied, "the target has equal or higher staff rank")
	}
	return nil
}

func higherIssuer() error {
	return rpcError(connect.CodePermissionDenied, "a higher-ranking staff member issued this punishment")
}
