package controlplane

import (
	"cmp"
	"context"
	"slices"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	// playerRoles indexes the players that hold at least one role.
	playerRoles table = "player_roles"
	// playerRoleChanges is the append-only audit log of applied role changes.
	playerRoleChanges table = "player_role_changes"

	playerMessageSubject = "nexus.player.message"
	// playerRolesSubject carries a PlayerRolesEvent after a player's roles change.
	playerRolesSubject = "nexus.player.roles"
	maxRoleReason      = 256
	maxRoleLookups     = 200
)

// staffRecord is the index entry of a player who holds at least one role.
type staffRecord struct {
	UpdatedAt time.Time `json:"updated_at,omitzero"`
	UpdatedBy string    `json:"updated_by,omitempty"`
}

// roleChange is one audit log entry. Actor is the signed principal that made
// the change: "admin:<name>" for an operator credential, "player:<uuid>" for a
// dashboard session.
type roleChange struct {
	Target string    `json:"target"`
	Actor  string    `json:"actor"`
	Before []string  `json:"before"`
	After  []string  `json:"after"`
	Reason string    `json:"reason,omitempty"`
	At     time.Time `json:"at"`
}

// roleActor is an authenticated caller allowed to administer roles.
type roleActor struct {
	principal string
	// operator is true for a direct admin credential, which may set any roles.
	operator bool
	// player is the acting player's UUID, empty for an operator.
	player string
	// rank is the acting player's highest staff rank.
	rank roles.Rank
	// grantable lists the roles the actor may grant or remove.
	grantable []string
}

// roleAdministrator authorizes the caller to administer roles: an operator
// credential, or a signed-in player whose stored roles grant at least one role.
func roleAdministrator(ctx context.Context, tx transaction) (roleActor, error) {
	claims := identity(ctx)
	denied := rpcError(connect.CodePermissionDenied, "role administration requires an operator credential or a role that grants roles")
	switch claims.Role {
	case "admin":
		return roleActor{principal: cmp.Or(claims.Subject, "admin"), operator: true, rank: roles.Operator, grantable: roles.IDs()}, nil
	case "player":
		raw, ok := strings.CutPrefix(claims.Subject, "player:")
		id, err := playerID(raw)
		if !ok || err != nil {
			return roleActor{}, denied
		}
		profile, _, err := get[*v1.PlayerProfile](tx, players, id)
		if err != nil {
			return roleActor{}, err
		}
		held := profile.GetRoles()
		grantable := roles.Grantable(held)
		if len(grantable) == 0 {
			return roleActor{}, denied
		}
		return roleActor{principal: "player:" + id, player: id, rank: roles.RankOf(held), grantable: grantable}, nil
	default:
		return roleActor{}, denied
	}
}

// authorizeChange applies the grant matrix to replacing target's roles before
// with after. An operator may set anything. A player may only add or remove
// roles they can grant, never their own roles, and never the roles of a
// player whose staff rank equals or exceeds theirs.
func (a roleActor) authorizeChange(target string, before, after []string) error {
	if a.operator {
		return nil
	}
	if target == a.player {
		return rpcError(connect.CodePermissionDenied, "you cannot change your own roles")
	}
	if roles.RankOf(before) >= a.rank {
		return rpcError(connect.CodePermissionDenied, "this player's staff rank equals or exceeds yours")
	}
	for _, role := range roles.Changed(before, after) {
		if !slices.Contains(a.grantable, role) {
			return rpcError(connect.CodePermissionDenied, "your roles cannot grant or remove "+role)
		}
	}
	return nil
}

// normalizeRoles validates role names and returns them without duplicates,
// in display order.
func normalizeRoles(raw []string) ([]string, error) {
	if _, unknown := roles.Unknown(raw); unknown {
		return nil, invalid("unknown role; valid roles are " + roles.List())
	}
	return roles.Order(raw), nil
}

// SetPlayerRoles replaces the roles on a player's profile and records the
// change in the audit log. A player who has not joined yet gets a profile, so
// the first administrator can be named before their first login.
func (s *Service) SetPlayerRoles(ctx context.Context, req *connect.Request[v1.SetPlayerRolesRequest]) (*connect.Response[v1.SetPlayerRolesResponse], error) {
	id, err := playerID(req.Msg.Uuid)
	if err != nil {
		return nil, err
	}
	requested, err := normalizeRoles(req.Msg.Roles)
	if err != nil {
		return nil, err
	}
	reason := strings.TrimSpace(req.Msg.Reason)
	if len(reason) > maxRoleReason || strings.ContainsFunc(reason, unicode.IsControl) {
		return nil, invalid("reason must be at most 256 bytes of printable text")
	}
	var profile *v1.PlayerProfile
	err = s.store.Write(ctx, func(tx transaction) error {
		actor, err := roleAdministrator(ctx, tx)
		if err != nil {
			return err
		}
		current, found, err := get[*v1.PlayerProfile](tx, players, id)
		if err != nil {
			return err
		}
		if !found {
			current = &v1.PlayerProfile{Uuid: id, Plan: "free", Locale: "en_US"}
		}
		before := current.Roles
		if err := actor.authorizeChange(id, before, requested); err != nil {
			return err
		}
		if slices.Equal(before, requested) {
			profile, err = profileWithQuota(tx, id, current)
			return err
		}
		now := s.now().UTC()
		current.Roles = requested
		if err := put(tx, players, id, cmp.Or(current.Plan, "free"), current); err != nil {
			return err
		}
		if len(requested) == 0 {
			err = tx.remove(playerRoles, id)
		} else {
			err = put(tx, playerRoles, id, "", staffRecord{UpdatedAt: now, UpdatedBy: actor.principal})
		}
		if err != nil {
			return err
		}
		entry, err := uuid.NewV7()
		if err != nil {
			return err
		}
		if err := put(tx, playerRoleChanges, entry.String(), id, roleChange{
			Target: id, Actor: actor.principal, Before: before, After: requested, Reason: reason, At: now,
		}); err != nil {
			return err
		}
		// Proxies and Paper servers reapply the online player's permission bundle.
		if err := queueEvent(tx, playerRolesSubject, &v1.PlayerRolesEvent{
			EventId: entry.String(), PlayerUuid: id, Roles: requested, ChangedAt: timestamppb.New(now),
		}); err != nil {
			return err
		}
		// The notice names the new roles only: no actor and no reason.
		if err := queueEvent(tx, playerMessageSubject, &v1.PlayerMessageEvent{
			PlayerUuids: []string{id}, Minimessage: rolesNotice(requested),
		}); err != nil {
			return err
		}
		profile, err = profileWithQuota(tx, id, current)
		return err
	})
	if err != nil {
		if connect.CodeOf(err) == connect.CodePermissionDenied {
			claims := identity(ctx)
			s.log.WarnContext(ctx, "role change denied", "principal", claims.Subject, "role", claims.Role,
				"target", id, "roles", requested)
		}
		return nil, err
	}
	return connect.NewResponse(&v1.SetPlayerRolesResponse{Profile: profile}), nil
}

func rolesNotice(held []string) string {
	if len(held) == 0 {
		return "<gray>Your network roles were removed."
	}
	return "<gray>Your network roles are now: <white>" + strings.Join(held, ", ") + "</white>."
}

// ListStaff returns the players that hold at least one role, highest display
// priority first and then by name. Callers are the same as for SetPlayerRoles.
func (s *Service) ListStaff(ctx context.Context, req *connect.Request[v1.ListStaffRequest]) (*connect.Response[v1.ListStaffResponse], error) {
	role := req.Msg.Role
	if role != "" && !roles.Known(role) {
		return nil, invalid("unknown role; valid roles are " + roles.List())
	}
	response := &v1.ListStaffResponse{}
	err := s.store.Read(ctx, func(tx transaction) error {
		if _, err := roleAdministrator(ctx, tx); err != nil {
			return err
		}
		index, err := scan[staffRecord](tx, playerRoles, "")
		if err != nil {
			return err
		}
		for _, entry := range index {
			profile, _, err := get[*v1.PlayerProfile](tx, players, entry.id)
			if err != nil {
				return err
			}
			// The profile is authoritative. An index entry without roles is stale.
			held := roles.Order(profile.GetRoles())
			if len(held) == 0 || role != "" && !slices.Contains(held, role) {
				continue
			}
			member := &v1.StaffMember{
				Uuid: entry.id, Name: profile.Name, Roles: held, LastSeen: profile.LastSeen,
				UpdatedBy: entry.value.UpdatedBy,
			}
			if !entry.value.UpdatedAt.IsZero() {
				member.UpdatedAt = timestamppb.New(entry.value.UpdatedAt)
			}
			response.Staff = append(response.Staff, member)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	slices.SortFunc(response.Staff, func(a, b *v1.StaffMember) int {
		return cmp.Or(
			cmp.Compare(roles.Index(a.Roles[0]), roles.Index(b.Roles[0])),
			cmp.Compare(strings.ToLower(a.Name), strings.ToLower(b.Name)),
			cmp.Compare(a.Uuid, b.Uuid),
		)
	})
	return connect.NewResponse(response), nil
}

// GetPlayerRoles returns the roles of up to 200 players. Proxies, lobbies and
// server workloads apply the matching permission bundles. A player without a
// profile has no roles.
func (s *Service) GetPlayerRoles(ctx context.Context, req *connect.Request[v1.GetPlayerRolesRequest]) (*connect.Response[v1.GetPlayerRolesResponse], error) {
	if len(req.Msg.Uuids) == 0 || len(req.Msg.Uuids) > maxRoleLookups {
		return nil, invalid("request between 1 and 200 player UUIDs")
	}
	ids := make([]string, 0, len(req.Msg.Uuids))
	for _, raw := range req.Msg.Uuids {
		id, err := playerID(raw)
		if err != nil {
			return nil, err
		}
		if !slices.Contains(ids, id) {
			ids = append(ids, id)
		}
	}
	response := &v1.GetPlayerRolesResponse{Players: make([]*v1.PlayerRoles, 0, len(ids))}
	err := s.store.Read(ctx, func(tx transaction) error {
		for _, id := range ids {
			profile, _, err := get[*v1.PlayerProfile](tx, players, id)
			if err != nil {
				return err
			}
			response.Players = append(response.Players, &v1.PlayerRoles{Uuid: id, Roles: roles.Order(profile.GetRoles())})
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

// PlayerRoleIDs reads the durable roles used by other control-plane services.
func (s *Service) PlayerRoleIDs(ctx context.Context, raw string) ([]string, error) {
	id, err := playerID(raw)
	if err != nil {
		return nil, err
	}
	var held []string
	err = s.store.Read(ctx, func(tx transaction) error {
		profile, _, err := get[*v1.PlayerProfile](tx, players, id)
		held = profile.GetRoles()
		return err
	})
	return held, err
}
