package controlplane

import (
	"context"
	"slices"
	"strings"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"google.golang.org/protobuf/proto"
)

// Players holding one role each, named for the role.
const (
	ownerPlayer  = "0a000000-0000-4000-8000-000000000001"
	adminPlayer  = "0a000000-0000-4000-8000-000000000002"
	seniorPlayer = "0a000000-0000-4000-8000-000000000003"
	modPlayer    = "0a000000-0000-4000-8000-000000000004"
	helperPlayer = "0a000000-0000-4000-8000-000000000005"
	hostPlayer   = "0a000000-0000-4000-8000-000000000006"
	plainPlayer  = "0a000000-0000-4000-8000-000000000007"
)

func seedRoleHolders(t *testing.T, s *Service) {
	t.Helper()
	for player, role := range map[string]string{
		ownerPlayer: "owner", adminPlayer: "admin", seniorPlayer: "senior_moderator", modPlayer: "moderator",
		helperPlayer: "helper", hostPlayer: "host",
	} {
		_, err := setRoles(admin(t), s, player, role)
		must(t, err)
	}
}

// TestRoleGrantMatrix checks who may add or remove which role, on whom.
func TestRoleGrantMatrix(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		denied := connect.CodePermissionDenied
		for _, tt := range []struct {
			name   string
			actor  string // "" for an operator credential
			target string
			roles  []string
			want   connect.Code
		}{
			{name: "operator bootstraps an owner", target: plainPlayer, roles: []string{"owner"}},
			{name: "operator changes an owner", target: ownerPlayer, roles: []string{"admin"}},
			{name: "owner grants admin", actor: ownerPlayer, target: plainPlayer, roles: []string{"admin"}},
			{name: "owner demotes an admin", actor: ownerPlayer, target: adminPlayer, roles: []string{"moderator"}},
			{name: "owner cannot grant owner", actor: ownerPlayer, target: plainPlayer, roles: []string{"owner"}, want: denied},
			{name: "owner cannot change their own roles", actor: ownerPlayer, target: ownerPlayer, roles: []string{"owner", "media"}, want: denied},
			{name: "admin grants senior moderator", actor: adminPlayer, target: plainPlayer, roles: []string{"senior_moderator", "builder"}},
			{name: "admin grants every non-staff role", actor: adminPlayer, target: plainPlayer, roles: []string{"host", "builder", "media"}},
			{name: "admin removes a moderator's role", actor: adminPlayer, target: modPlayer},
			{name: "admin cannot grant admin", actor: adminPlayer, target: plainPlayer, roles: []string{"admin"}, want: denied},
			{name: "admin cannot change an owner", actor: adminPlayer, target: ownerPlayer, roles: []string{"owner", "host"}, want: denied},
			{name: "senior moderator grants helper", actor: seniorPlayer, target: plainPlayer, roles: []string{"helper"}},
			{name: "senior moderator removes helper and keeps host", actor: seniorPlayer, target: helperPlayer, roles: []string{"host", "helper"}, want: denied},
			{name: "senior moderator removes helper", actor: seniorPlayer, target: helperPlayer},
			{name: "senior moderator cannot grant moderator", actor: seniorPlayer, target: plainPlayer, roles: []string{"moderator"}, want: denied},
			{name: "senior moderator cannot grant host", actor: seniorPlayer, target: plainPlayer, roles: []string{"host"}, want: denied},
			{name: "senior moderator cannot remove moderator", actor: seniorPlayer, target: modPlayer, roles: []string{"helper"}, want: denied},
			{name: "senior moderator cannot change an admin", actor: seniorPlayer, target: adminPlayer, roles: []string{"admin", "helper"}, want: denied},
			{name: "senior moderator cannot change a peer", actor: seniorPlayer, target: seniorPlayer, want: denied},
			{name: "moderator administers nothing", actor: modPlayer, target: plainPlayer, roles: []string{"helper"}, want: denied},
			{name: "helper administers nothing", actor: helperPlayer, target: plainPlayer, roles: []string{"helper"}, want: denied},
			{name: "host administers nothing", actor: hostPlayer, target: plainPlayer, roles: []string{"host"}, want: denied},
		} {
			t.Run(tt.name, func(t *testing.T) {
				// Each case starts from the same roles in the shared store.
				s, _ := testServiceWith(t, store)
				seedRoleHolders(t, s)
				_, err := setRoles(admin(t), s, plainPlayer)
				must(t, err)
				ctx := admin(t)
				if tt.actor != "" {
					ctx = webPlayer(t, tt.actor)
				}
				before := roleChanges(t, s, tt.target)
				profile, err := setRoles(ctx, s, tt.target, tt.roles...)
				if tt.want == 0 {
					must(t, err)
				} else {
					code(t, err, tt.want)
					if after := roleChanges(t, s, tt.target); len(after) != len(before) {
						t.Fatalf("a denied change reached the audit log: %+v", after)
					}
					return
				}
				if !slices.Equal(profile.Roles, orderedRoles(tt.roles)) {
					t.Fatalf("roles = %v, want %v", profile.Roles, tt.roles)
				}
			})
		}
	})
}

func orderedRoles(held []string) []string {
	order := []string{"owner", "admin", "senior_moderator", "moderator", "helper", "media", "host", "builder"}
	var out []string
	for _, role := range order {
		if slices.Contains(held, role) {
			out = append(out, role)
		}
	}
	return out
}

// TestStaffListCallers lets every role administrator list staff, highest rank first.
func TestStaffListCallers(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	seedRoleHolders(t, s)
	for _, actor := range []string{ownerPlayer, adminPlayer, seniorPlayer} {
		listed := staff(t, webPlayer(t, actor), s, "")
		var ids []string
		for _, member := range listed {
			ids = append(ids, member.Uuid)
		}
		want := []string{ownerPlayer, adminPlayer, seniorPlayer, modPlayer, helperPlayer, hostPlayer}
		if !slices.Equal(ids, want) {
			t.Fatalf("%s listed %v, want %v", actor, ids, want)
		}
	}
	for _, actor := range []string{modPlayer, helperPlayer, hostPlayer, plainPlayer} {
		_, err := s.ListStaff(webPlayer(t, actor), connect.NewRequest(&v1.ListStaffRequest{}))
		code(t, err, connect.CodePermissionDenied)
	}
	if helpers := staff(t, webPlayer(t, seniorPlayer), s, "helper"); len(helpers) != 1 || helpers[0].Uuid != helperPlayer {
		t.Fatalf("helper filter returned %v", helpers)
	}
}

// TestPlayerRolesEvent publishes the new roles after each applied change and
// nothing after a no-op or a denied change.
func TestPlayerRolesEvent(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	seedRoleHolders(t, s)
	must(t, s.flushEvents(t.Context()))
	bus.mu.Lock()
	bus.events = nil
	bus.mu.Unlock()

	_, err := setRoles(webPlayer(t, seniorPlayer), s, plainPlayer, "helper")
	must(t, err)
	_, err = setRoles(webPlayer(t, seniorPlayer), s, plainPlayer, "helper")
	must(t, err)
	_, err = setRoles(webPlayer(t, seniorPlayer), s, plainPlayer, "helper", "moderator")
	code(t, err, connect.CodePermissionDenied)
	_, err = setRoles(webPlayer(t, adminPlayer), s, plainPlayer)
	must(t, err)
	must(t, s.flushEvents(t.Context()))

	var events []*v1.PlayerRolesEvent
	for _, event := range bus.events {
		if event.Subject != playerRolesSubject {
			continue
		}
		var payload v1.PlayerRolesEvent
		must(t, proto.Unmarshal(event.Payload, &payload))
		events = append(events, &payload)
	}
	if len(events) != 2 {
		t.Fatalf("published %d role events, want 2: %v", len(events), events)
	}
	if events[0].PlayerUuid != plainPlayer || !slices.Equal(events[0].Roles, []string{"helper"}) ||
		events[0].EventId == "" || events[0].ChangedAt == nil {
		t.Fatalf("unexpected grant event %v", events[0])
	}
	if events[1].PlayerUuid != plainPlayer || len(events[1].Roles) != 0 || events[1].EventId == events[0].EventId {
		t.Fatalf("unexpected removal event %v", events[1])
	}
}

func TestGetPlayerRoles(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	seedRoleHolders(t, s)
	_, err := setRoles(admin(t), s, hostPlayer, "builder", "host", "media")
	must(t, err)
	reply, err := s.GetPlayerRoles(asRole(t.Context(), "proxy", "proxy:edge"), connect.NewRequest(&v1.GetPlayerRolesRequest{
		Uuids: []string{hostPlayer, plainPlayer, strings.ToUpper(hostPlayer), modPlayer},
	}))
	must(t, err)
	var got []string
	for _, player := range reply.Msg.Players {
		got = append(got, player.Uuid+"="+strings.Join(player.Roles, ","))
	}
	want := []string{hostPlayer + "=media,host,builder", plainPlayer + "=", modPlayer + "=moderator"}
	if !slices.Equal(got, want) {
		t.Fatalf("GetPlayerRoles = %v, want %v", got, want)
	}
	for name, uuids := range map[string][]string{
		"none":      nil,
		"too many":  slices.Repeat([]string{plainPlayer}, maxRoleLookups+1),
		"malformed": {plainPlayer, "nobody"},
	} {
		_, err := s.GetPlayerRoles(lobby(t), connect.NewRequest(&v1.GetPlayerRolesRequest{Uuids: uuids}))
		if connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Fatalf("%s: code %v", name, connect.CodeOf(err))
		}
	}
}

// TestGetPlayerRolesCallers lets every workload that applies role bundles read
// roles, including world-scoped server credentials, and nobody else.
func TestGetPlayerRolesCallers(t *testing.T) {
	t.Parallel()
	procedure := nexusv1connect.PlayerServiceGetPlayerRolesProcedure
	for _, tt := range []struct {
		claims platform.Claims
		want   bool
	}{
		{platform.Claims{Role: "admin", Subject: "admin:ops"}, true},
		{platform.Claims{Role: "proxy", Subject: "proxy:edge"}, true},
		{platform.Claims{Role: "lobby", Subject: "server:lobby-1"}, true},
		{platform.Claims{Role: "server", Subject: "server:uhc-1"}, true},
		{platform.Claims{Role: "server", Subject: "server:world", ServerUID: "uid-1"}, true},
		{platform.Claims{Role: "agent", Subject: "agent:uhc-1"}, false},
		{platform.Claims{Role: "player", Subject: "player:" + plainPlayer}, false},
		{platform.Claims{Role: "moderator", Subject: "moderator:proxy/edge"}, false},
	} {
		if got := procedureAllowed(tt.claims, procedure, &v1.GetPlayerRolesRequest{}); got != tt.want {
			t.Errorf("%s/%s allowed = %v, want %v", tt.claims.Role, tt.claims.Subject, got, tt.want)
		}
	}
	_ = context.Background
}
