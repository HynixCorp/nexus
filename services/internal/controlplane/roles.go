package controlplane

import (
	"cmp"
	"context"
	"slices"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	// playerRoles indexes the players that hold at least one role.
	playerRoles table = "player_roles"
	// playerRoleChanges is the append-only audit log of applied role changes.
	playerRoleChanges table = "player_role_changes"

	playerMessageSubject = "nexus.player.message"
	adminRole            = "admin"
	maxRoleReason        = 256
)

// assignableRoles lists every role a profile may hold, highest rank first.
// Moderation ranks players by "admin" and "moderator". "host" marks event
// hosts and grants nothing in the moderation hierarchy.
var assignableRoles = []string{adminRole, "moderator", "host"}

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
	// operator is true for a direct admin credential, which alone may grant or
	// remove the admin role.
	operator bool
}

// roleAdministrator authorizes the caller to administer roles: an operator
// credential, or a signed-in player whose stored profile has the admin role.
func roleAdministrator(ctx context.Context, tx transaction) (roleActor, error) {
	claims := identity(ctx)
	denied := rpcError(connect.CodePermissionDenied, "role administration requires an administrator")
	switch claims.Role {
	case adminRole:
		return roleActor{principal: cmp.Or(claims.Subject, "admin"), operator: true}, nil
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
		if !slices.Contains(profile.GetRoles(), adminRole) {
			return roleActor{}, denied
		}
		return roleActor{principal: "player:" + id}, nil
	default:
		return roleActor{}, denied
	}
}

// normalizeRoles validates role names and returns them without duplicates,
// highest rank first.
func normalizeRoles(raw []string) ([]string, error) {
	for _, role := range raw {
		if !slices.Contains(assignableRoles, role) {
			return nil, invalid("unknown role; valid roles are " + strings.Join(assignableRoles, ", "))
		}
	}
	return knownRoles(raw), nil
}

// knownRoles returns the assignable roles among raw, highest rank first.
func knownRoles(raw []string) []string {
	roles := make([]string, 0, len(raw))
	for _, role := range assignableRoles {
		if slices.Contains(raw, role) {
			roles = append(roles, role)
		}
	}
	return roles
}

// SetPlayerRoles replaces the roles on a player's profile and records the
// change in the audit log. A player who has not joined yet gets a profile, so
// the first administrator can be named before their first login.
func (s *Service) SetPlayerRoles(ctx context.Context, req *connect.Request[v1.SetPlayerRolesRequest]) (*connect.Response[v1.SetPlayerRolesResponse], error) {
	id, err := playerID(req.Msg.Uuid)
	if err != nil {
		return nil, err
	}
	roles, err := normalizeRoles(req.Msg.Roles)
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
		if !actor.operator && (slices.Contains(before, adminRole) || slices.Contains(roles, adminRole)) {
			return rpcError(connect.CodePermissionDenied,
				"only an operator credential can grant or remove the admin role, or change an administrator")
		}
		if slices.Equal(before, roles) {
			profile, err = profileWithQuota(tx, id, current)
			return err
		}
		now := s.now().UTC()
		current.Roles = roles
		if err := put(tx, players, id, cmp.Or(current.Plan, "free"), current); err != nil {
			return err
		}
		if len(roles) == 0 {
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
			Target: id, Actor: actor.principal, Before: before, After: roles, Reason: reason, At: now,
		}); err != nil {
			return err
		}
		// The notice names the new roles only: no actor and no reason.
		if err := queueEvent(tx, playerMessageSubject, &v1.PlayerMessageEvent{
			PlayerUuids: []string{id}, Minimessage: rolesNotice(roles),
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
				"target", id, "roles", roles)
		}
		return nil, err
	}
	return connect.NewResponse(&v1.SetPlayerRolesResponse{Profile: profile}), nil
}

func rolesNotice(roles []string) string {
	if len(roles) == 0 {
		return "<gray>Your network roles were removed."
	}
	return "<gray>Your network roles are now: <white>" + strings.Join(roles, ", ") + "</white>."
}

// ListStaff returns the players that hold at least one role, highest rank
// first and then by name.
func (s *Service) ListStaff(ctx context.Context, req *connect.Request[v1.ListStaffRequest]) (*connect.Response[v1.ListStaffResponse], error) {
	role := req.Msg.Role
	if role != "" && !slices.Contains(assignableRoles, role) {
		return nil, invalid("unknown role; valid roles are " + strings.Join(assignableRoles, ", "))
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
			held := knownRoles(profile.GetRoles())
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
			cmp.Compare(slices.Index(assignableRoles, a.Roles[0]), slices.Index(assignableRoles, b.Roles[0])),
			cmp.Compare(strings.ToLower(a.Name), strings.ToLower(b.Name)),
			cmp.Compare(a.Uuid, b.Uuid),
		)
	})
	return connect.NewResponse(response), nil
}
