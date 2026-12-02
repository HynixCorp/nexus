package moderation

import (
	"context"
	"fmt"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
)

// ProfileReader resolves durable player roles, including for offline players.
// The control-plane service implements it.
type ProfileReader interface {
	GetProfile(context.Context, *connect.Request[v1.GetProfileRequest]) (*connect.Response[v1.GetProfileResponse], error)
}

// rank orders moderation authority. Stored punishments keep their issuer's rank
// (moderation_punishments.issuer_rank), so the values come from the shared role
// catalog and are part of the schema.
type rank = roles.Rank

const (
	// playerRank has no staff authority.
	playerRank = roles.None
	// helperRank is a "helper" profile role: warnings, kicks, bounded mutes and reports.
	helperRank = roles.Helper
	// moderatorRank is a "moderator" profile role, a direct moderator credential or the proxy console.
	moderatorRank = roles.Moderator
	// seniorModeratorRank is a "senior_moderator" profile role. IP-linked punishments need it.
	seniorModeratorRank = roles.SeniorModerator
	// adminRank is an "admin" profile role.
	adminRank = roles.Admin
	// operatorRank is a direct admin service credential. It outranks every player.
	operatorRank = roles.Operator
)

// DefaultHelperMuteLimit is the longest temporary mute a helper may issue.
const DefaultHelperMuteLimit = 24 * time.Hour

// WithHelperMuteLimit replaces DefaultHelperMuteLimit. A limit below one second
// keeps the default.
func WithHelperMuteLimit(limit time.Duration) Option {
	return func(s *service) {
		if limit >= time.Second {
			s.helperMute = limit
		}
	}
}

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
	return roles.RankOf(reply.Msg.Profile.Roles), nil
}

// directRank is the authority of a caller acting as its own signed subject: an
// operator credential, a direct moderator credential or the staff proxy's console.
func directRank(id identity) rank {
	if id.claims.Role == "admin" {
		return operatorRank
	}
	return moderatorRank
}

// actorRank resolves the authority of the caller. Direct credentials carry their
// own rank. A staff player acting through the trusted proxy holds only the rank
// of their profile roles, which the interceptor resolved and checked.
func (s *service) actorRank(ctx context.Context) rank {
	id := caller(ctx)
	if id.delegatedPlayer() {
		return id.rank
	}
	return directRank(id)
}

// requirement is the least rank a delegated staff player needs for a request.
type requirement struct {
	rank    rank
	message string
}

// requirementFor maps a staff request to its minimum player rank. Requests the
// table does not name need a moderator, so a new RPC never defaults to helper.
func (s *service) requirementFor(msg any) requirement {
	switch r := msg.(type) {
	case *v1.IssuePunishmentRequest:
		switch {
		case r.IpHash != "":
			return requirement{seniorModeratorRank, "IP-linked punishments require the senior_moderator role or higher"}
		case r.Kind == v1.PunishmentKind_PUNISHMENT_KIND_WARN, r.Kind == v1.PunishmentKind_PUNISHMENT_KIND_KICK:
			return requirement{helperRank, ""}
		case r.Kind == v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE:
			if r.Duration == nil || r.Duration.AsDuration() <= s.helperMute {
				return requirement{helperRank, ""}
			}
			return requirement{moderatorRank, fmt.Sprintf("helpers can mute for at most %s; a longer mute requires the moderator role or higher",
				s.helperMute)}
		default:
			return requirement{moderatorRank, "bans and permanent mutes require the moderator role or higher"}
		}
	case *v1.ListReportsRequest, *v1.ClaimReportRequest, *v1.AddReportNoteRequest, *v1.SendStaffChatRequest:
		return requirement{helperRank, ""}
	case *v1.ResolveReportRequest:
		return requirement{moderatorRank, "resolving reports requires the moderator role or higher"}
	case *v1.ExtendPunishmentRequest:
		return requirement{moderatorRank, "extending punishments requires the moderator role or higher"}
	case *v1.RevokePunishmentRequest:
		return requirement{moderatorRank, "lifting punishments requires the moderator role or higher"}
	case *v1.HistoryRequest, *v1.FindAltsRequest:
		return requirement{moderatorRank, "punishment history and alt lookups require the moderator role or higher"}
	default:
		return requirement{moderatorRank, "this action requires the moderator role or higher"}
	}
}

// authorizeStaffPlayer ranks the staff player a trusted proxy acts for. Only
// profile roles grant authority: a player without a staff role is denied even
// though the proxy's permission check passed.
func (s *service) authorizeStaffPlayer(ctx context.Context, id string, msg any) (rank, error) {
	level, err := s.playerRank(ctx, id)
	if err != nil {
		return playerRank, err
	}
	if level == playerRank {
		return playerRank, rpcError(connect.CodePermissionDenied, "a staff role is required for moderation actions")
	}
	if need := s.requirementFor(msg); level < need.rank {
		return playerRank, rpcError(connect.CodePermissionDenied, need.message)
	}
	return level, nil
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
