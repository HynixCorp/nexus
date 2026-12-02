// Package roles defines the network roles a player profile can hold, their
// staff ranks and who may grant them. The control plane enforces role
// administration with it and moderation ranks actors and targets with it.
//
// The canonical catalog, which also carries display prefixes and in-game
// permission nodes, is platform/client/src/main/resources/nexus/roles.json.
// A test in this package reads that file and fails when the role IDs, ranks or
// grant rules here drift from it.
package roles

import (
	"slices"
	"strings"
)

// Rank orders staff authority. Moderation stores the rank a punishment was
// issued with (moderation_punishments.issuer_rank), so the numeric values are
// part of the schema. They are spaced so a new level can be inserted without
// reinterpreting stored rows.
type Rank int

const (
	// None is a player without a staff role.
	None Rank = 0
	// Helper is trial staff: warnings, kicks, bounded mutes and reports.
	Helper Rank = 10
	// Moderator adds bans, unbounded mutes, history and alt lookups.
	Moderator Rank = 20
	// SeniorModerator adds IP-linked punishments and may grant helper.
	SeniorModerator Rank = 30
	// Admin holds all moderation and may grant every role below admin.
	Admin Rank = 40
	// Owner is the highest player role and the only one that grants admin.
	Owner Rank = 50
	// Operator is a direct admin service credential. It outranks every player.
	Operator Rank = 60
)

// Role names, as stored in PlayerProfile.roles.
const (
	OwnerRole           = "owner"
	AdminRole           = "admin"
	SeniorModeratorRole = "senior_moderator"
	ModeratorRole       = "moderator"
	HelperRole          = "helper"
	MediaRole           = "media"
	HostRole            = "host"
	BuilderRole         = "builder"
)

// Role is one entry of the catalog.
type Role struct {
	// ID is the exact, lower-case name stored on profiles.
	ID string
	// Rank is the staff rank, None for display and event roles.
	Rank Rank
	// Grants lists the roles a holder may grant or remove. It is not inherited.
	Grants []string
}

// catalog lists every assignable role in display order: staff from the highest
// rank down, then the roles without a rank.
var catalog = []Role{
	{ID: OwnerRole, Rank: Owner, Grants: []string{AdminRole, SeniorModeratorRole, ModeratorRole, HelperRole, HostRole, BuilderRole, MediaRole}},
	{ID: AdminRole, Rank: Admin, Grants: []string{SeniorModeratorRole, ModeratorRole, HelperRole, HostRole, BuilderRole, MediaRole}},
	{ID: SeniorModeratorRole, Rank: SeniorModerator, Grants: []string{HelperRole}},
	{ID: ModeratorRole, Rank: Moderator},
	{ID: HelperRole, Rank: Helper},
	{ID: MediaRole},
	{ID: HostRole},
	{ID: BuilderRole},
}

// All returns the catalog in display order. Callers must not modify it.
func All() []Role { return catalog }

// IDs returns every assignable role name in display order.
func IDs() []string {
	ids := make([]string, len(catalog))
	for i, role := range catalog {
		ids[i] = role.ID
	}
	return ids
}

// Lookup returns the catalog entry for id.
func Lookup(id string) (Role, bool) {
	for _, role := range catalog {
		if role.ID == id {
			return role, true
		}
	}
	return Role{}, false
}

// Known reports whether id names an assignable role.
func Known(id string) bool {
	_, ok := Lookup(id)
	return ok
}

// Index returns the display position of a role, or len(catalog) when unknown.
func Index(id string) int {
	for i, role := range catalog {
		if role.ID == id {
			return i
		}
	}
	return len(catalog)
}

// Order returns the known roles among held, without duplicates, in display order.
func Order(held []string) []string {
	ordered := make([]string, 0, len(held))
	for _, role := range catalog {
		if slices.Contains(held, role.ID) {
			ordered = append(ordered, role.ID)
		}
	}
	return ordered
}

// Unknown returns the first entry of raw that is not an assignable role.
func Unknown(raw []string) (string, bool) {
	for _, role := range raw {
		if !Known(role) {
			return role, true
		}
	}
	return "", false
}

// List returns the role names for error messages and help text.
func List() string { return strings.Join(IDs(), ", ") }

// RankOf returns the highest staff rank among held. Unknown roles carry none.
func RankOf(held []string) Rank {
	rank := None
	for _, id := range held {
		if role, ok := Lookup(id); ok && role.Rank > rank {
			rank = role.Rank
		}
	}
	return rank
}

// Grantable returns the roles a player holding held may grant or remove, in
// display order: the union of each held role's grants.
func Grantable(held []string) []string {
	var grantable []string
	for _, id := range held {
		if role, ok := Lookup(id); ok {
			grantable = append(grantable, role.Grants...)
		}
	}
	return Order(grantable)
}

// Changed returns the roles that differ between before and after: those added
// and those removed.
func Changed(before, after []string) []string {
	var changed []string
	for _, role := range after {
		if !slices.Contains(before, role) {
			changed = append(changed, role)
		}
	}
	for _, role := range before {
		if !slices.Contains(after, role) {
			changed = append(changed, role)
		}
	}
	return Order(changed)
}
