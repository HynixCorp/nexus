package roles

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

// catalogFile is the canonical role catalog that Velocity and Paper load.
var catalogFile = filepath.Join("..", "..", "..", "..", "platform", "client", "src", "main", "resources", "nexus", "roles.json")

type catalogEntry struct {
	ID     string   `json:"id"`
	Rank   int      `json:"rank"`
	Grants []string `json:"grants"`
}

func readCatalog(t *testing.T) []catalogEntry {
	t.Helper()
	data, err := os.ReadFile(catalogFile)
	if err != nil {
		t.Fatalf("read the canonical catalog: %v", err)
	}
	var file struct {
		Schema int            `json:"schema"`
		Roles  []catalogEntry `json:"roles"`
	}
	if err := json.Unmarshal(data, &file); err != nil {
		t.Fatalf("parse %s: %v", catalogFile, err)
	}
	if file.Schema != 1 {
		t.Fatalf("catalog schema = %d, want 1", file.Schema)
	}
	return file.Roles
}

// TestCatalogMatchesCanonicalFile fails when role IDs, their order, ranks or
// grant rules differ from platform/client's roles.json.
func TestCatalogMatchesCanonicalFile(t *testing.T) {
	entries := readCatalog(t)
	ids := make([]string, len(entries))
	for i, entry := range entries {
		ids[i] = entry.ID
	}
	if !slices.Equal(ids, IDs()) {
		t.Fatalf("role IDs drifted:\n  roles.json %v\n  Go         %v", ids, IDs())
	}
	for _, entry := range entries {
		role, _ := Lookup(entry.ID)
		if int(role.Rank) != entry.Rank {
			t.Errorf("%s rank: roles.json %d, Go %d", entry.ID, entry.Rank, role.Rank)
		}
		if want := Order(entry.Grants); !slices.Equal(want, Order(role.Grants)) || len(want) != len(entry.Grants) {
			t.Errorf("%s grants: roles.json %v, Go %v", entry.ID, entry.Grants, role.Grants)
		}
	}
}

// TestGrantRules checks the invariants role administration relies on.
func TestGrantRules(t *testing.T) {
	for _, role := range All() {
		for _, granted := range role.Grants {
			target, ok := Lookup(granted)
			switch {
			case !ok:
				t.Errorf("%s grants unknown role %q", role.ID, granted)
			case role.Rank == None:
				t.Errorf("%s has no staff rank but grants %s", role.ID, granted)
			case target.Rank >= role.Rank:
				t.Errorf("%s (rank %d) grants %s at rank %d", role.ID, role.Rank, granted, target.Rank)
			}
		}
		if role.ID != OwnerRole && slices.Contains(role.Grants, AdminRole) {
			t.Errorf("only the owner may grant admin, %s does", role.ID)
		}
	}
	if slices.ContainsFunc(All(), func(role Role) bool { return slices.Contains(role.Grants, OwnerRole) }) {
		t.Error("no player role may grant owner")
	}
	if Operator <= Owner {
		t.Error("an operator credential must outrank every player role")
	}
}

func TestRankOf(t *testing.T) {
	cases := map[string]struct {
		held []string
		want Rank
	}{
		"no roles":           {nil, None},
		"display roles only": {[]string{HostRole, MediaRole, BuilderRole}, None},
		"unknown role":       {[]string{"superuser"}, None},
		"helper":             {[]string{HelperRole}, Helper},
		"highest wins":       {[]string{HostRole, ModeratorRole, HelperRole}, Moderator},
		"senior":             {[]string{SeniorModeratorRole}, SeniorModerator},
		"admin":              {[]string{AdminRole, MediaRole}, Admin},
		"owner":              {[]string{OwnerRole}, Owner},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			if got := RankOf(tc.held); got != tc.want {
				t.Fatalf("RankOf(%v) = %d, want %d", tc.held, got, tc.want)
			}
		})
	}
}

func TestGrantable(t *testing.T) {
	cases := map[string]struct {
		held []string
		want []string
	}{
		"player":    {nil, nil},
		"host":      {[]string{HostRole}, nil},
		"helper":    {[]string{HelperRole}, nil},
		"moderator": {[]string{ModeratorRole}, nil},
		"senior":    {[]string{SeniorModeratorRole}, []string{HelperRole}},
		"admin":     {[]string{AdminRole}, []string{SeniorModeratorRole, ModeratorRole, HelperRole, MediaRole, HostRole, BuilderRole}},
		"owner":     {[]string{OwnerRole}, []string{AdminRole, SeniorModeratorRole, ModeratorRole, HelperRole, MediaRole, HostRole, BuilderRole}},
		"union":     {[]string{SeniorModeratorRole, HostRole}, []string{HelperRole}},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			if got := Grantable(tc.held); !slices.Equal(got, tc.want) {
				t.Fatalf("Grantable(%v) = %v, want %v", tc.held, got, tc.want)
			}
		})
	}
}

func TestOrderAndChanged(t *testing.T) {
	if got := Order([]string{"host", "unknown", "admin", "host", "helper"}); !slices.Equal(got, []string{"admin", "helper", "host"}) {
		t.Fatalf("Order = %v", got)
	}
	if got := Changed([]string{"moderator", "host"}, []string{"host", "helper"}); !slices.Equal(got, []string{"moderator", "helper"}) {
		t.Fatalf("Changed = %v", got)
	}
	if got := Changed([]string{"host"}, []string{"host"}); len(got) != 0 {
		t.Fatalf("Changed without a difference = %v", got)
	}
	if role, ok := Unknown([]string{"host", "root"}); !ok || role != "root" {
		t.Fatalf("Unknown = %q, %v", role, ok)
	}
}
