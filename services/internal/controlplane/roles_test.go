package controlplane

import (
	"context"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"google.golang.org/protobuf/proto"
)

func setRoles(ctx context.Context, s *Service, player string, roles ...string) (*v1.PlayerProfile, error) {
	reply, err := s.SetPlayerRoles(ctx, connect.NewRequest(&v1.SetPlayerRolesRequest{Uuid: player, Roles: roles}))
	if err != nil {
		return nil, err
	}
	return reply.Msg.Profile, nil
}

func staff(t *testing.T, ctx context.Context, s *Service, role string) []*v1.StaffMember {
	t.Helper()
	reply, err := s.ListStaff(ctx, connect.NewRequest(&v1.ListStaffRequest{Role: role}))
	must(t, err)
	return reply.Msg.Staff
}

func roleChanges(t *testing.T, s *Service, player string) []roleChange {
	t.Helper()
	var changes []roleChange
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		rows, err := scan[roleChange](tx, playerRoleChanges, player)
		for _, row := range rows {
			changes = append(changes, row.value)
		}
		return err
	}))
	return changes
}

func webPlayer(t *testing.T, player string) context.Context {
	return asRole(t.Context(), "player", "player:"+player)
}

func TestRoleAdministrationContract(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 12, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }

		// The first administrator is named before ever joining the network.
		profile, err := setRoles(admin(t), s, ownerID, "moderator", "admin", "moderator")
		must(t, err)
		if !slices.Equal(profile.Roles, []string{"admin", "moderator"}) || profile.Plan != "free" ||
			profile.MaxOwnedServers != 1 || profile.FirstSeen != nil {
			t.Fatalf("unexpected bootstrap profile %v", profile)
		}
		now = now.Add(time.Minute)
		touched, err := s.TouchProfile(asRole(t.Context(), "proxy", "proxy:edge"), connect.NewRequest(&v1.TouchProfileRequest{
			Player: &v1.PlayerRef{Uuid: ownerID, Name: "Zed"}, ProxyId: "edge",
		}))
		must(t, err)
		if !slices.Equal(touched.Msg.Profile.Roles, []string{"admin", "moderator"}) ||
			!touched.Msg.Profile.FirstSeen.AsTime().Equal(now) {
			t.Fatalf("first login changed roles or left first_seen unset: %v", touched.Msg.Profile)
		}
		_, err = s.TouchProfile(asRole(t.Context(), "proxy", "proxy:edge"), connect.NewRequest(&v1.TouchProfileRequest{
			Player: &v1.PlayerRef{Uuid: friendID, Name: "amy"}, ProxyId: "edge",
		}))
		must(t, err)

		// A dashboard administrator manages the roles below their own.
		request := &v1.SetPlayerRolesRequest{Uuid: friendID, Roles: []string{"host", "moderator"}, Reason: "  joined the team "}
		reply, err := s.SetPlayerRoles(webPlayer(t, ownerID), connect.NewRequest(request))
		must(t, err)
		if !slices.Equal(reply.Msg.Profile.Roles, []string{"moderator", "host"}) || reply.Msg.Profile.Name != "amy" {
			t.Fatalf("unexpected staff profile %v", reply.Msg.Profile)
		}
		// Repeating a change is a no-op and leaves no audit entry.
		_, err = s.SetPlayerRoles(webPlayer(t, ownerID), connect.NewRequest(request))
		must(t, err)

		all := staff(t, admin(t), s, "")
		if len(all) != 2 || all[0].Uuid != ownerID || all[0].Name != "Zed" || all[0].UpdatedBy != "admin:test" ||
			all[1].Uuid != friendID || all[1].UpdatedBy != "player:"+ownerID || !all[1].UpdatedAt.AsTime().Equal(now) ||
			!all[1].LastSeen.AsTime().Equal(now) || !slices.Equal(all[1].Roles, []string{"moderator", "host"}) {
			t.Fatalf("unexpected staff list %v", all)
		}
		if moderators := staff(t, webPlayer(t, ownerID), s, "moderator"); len(moderators) != 2 {
			t.Fatalf("moderator filter returned %v", moderators)
		}
		if hosts := staff(t, admin(t), s, "host"); len(hosts) != 1 || hosts[0].Uuid != friendID {
			t.Fatalf("host filter returned %v", hosts)
		}

		changes := roleChanges(t, s, friendID)
		if len(changes) != 1 || changes[0].Actor != "player:"+ownerID || changes[0].Reason != "joined the team" ||
			len(changes[0].Before) != 0 || !slices.Equal(changes[0].After, []string{"moderator", "host"}) ||
			!changes[0].At.Equal(now) || changes[0].Target != friendID {
			t.Fatalf("unexpected audit log %+v", changes)
		}

		// Removing every role drops the player from the staff list and keeps the history.
		cleared, err := setRoles(admin(t), s, friendID)
		must(t, err)
		if len(cleared.Roles) != 0 {
			t.Fatalf("roles survived a clear: %v", cleared)
		}
		if remaining := staff(t, admin(t), s, ""); len(remaining) != 1 || remaining[0].Uuid != ownerID {
			t.Fatalf("unexpected staff after clear %v", remaining)
		}
		if changes = roleChanges(t, s, friendID); len(changes) != 2 || changes[1].Actor != "admin:test" ||
			!slices.Equal(changes[1].Before, []string{"moderator", "host"}) || len(changes[1].After) != 0 {
			t.Fatalf("unexpected audit log after clear %+v", changes)
		}

		// Each applied change tells the player their new roles, and nothing else.
		must(t, s.flushEvents(t.Context()))
		var notices []string
		for _, event := range bus.events {
			if event.Subject != playerMessageSubject {
				continue
			}
			var message v1.PlayerMessageEvent
			must(t, proto.Unmarshal(event.Payload, &message))
			if len(message.PlayerUuids) != 1 || strings.Contains(message.Minimessage, "joined the team") ||
				strings.Contains(message.Minimessage, ownerID) || strings.Contains(message.Minimessage, "admin:test") {
				t.Fatalf("notice leaks the actor or the reason: %v", &message)
			}
			notices = append(notices, message.PlayerUuids[0]+" "+message.Minimessage)
		}
		want := []string{
			ownerID + " " + rolesNotice([]string{"admin", "moderator"}),
			friendID + " " + rolesNotice([]string{"moderator", "host"}),
			friendID + " " + rolesNotice(nil),
		}
		if !slices.Equal(notices, want) {
			t.Fatalf("unexpected notices %q", notices)
		}
	})
}

func TestRoleAdministrationAuthorization(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	_, err := setRoles(admin(t), s, ownerID, "admin")
	must(t, err)
	_, err = setRoles(admin(t), s, otherID, "admin")
	must(t, err)
	_, err = setRoles(admin(t), s, friendID, "moderator")
	must(t, err)

	target := "c5a94d5e-6b36-4c35-b3b9-0a4a1dc3a1f1"
	for _, test := range []struct {
		name   string
		ctx    context.Context
		player string
		roles  []string
		want   connect.Code
	}{
		{name: "operator grants admin", ctx: admin(t), player: target, roles: []string{"admin"}},
		{name: "operator demotes an administrator", ctx: admin(t), player: target, roles: []string{"host"}},
		{name: "administrator grants moderator", ctx: webPlayer(t, ownerID), player: target, roles: []string{"moderator"}},
		{name: "administrator removes roles", ctx: webPlayer(t, ownerID), player: target},
		{name: "administrator grants admin", ctx: webPlayer(t, ownerID), player: target, roles: []string{"admin"}, want: connect.CodePermissionDenied},
		{name: "administrator demotes another administrator", ctx: webPlayer(t, ownerID), player: otherID, roles: []string{"moderator"}, want: connect.CodePermissionDenied},
		{name: "administrator changes their own roles", ctx: webPlayer(t, ownerID), player: ownerID, want: connect.CodePermissionDenied},
		{name: "moderator", ctx: webPlayer(t, friendID), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "player without a profile", ctx: webPlayer(t, target), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "malformed session subject", ctx: asRole(t.Context(), "player", ownerID), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "lobby", ctx: lobby(t), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "proxy", ctx: asRole(t.Context(), "proxy", "proxy:edge"), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "anonymous", ctx: asRole(t.Context(), "anonymous", ""), player: target, roles: []string{"host"}, want: connect.CodePermissionDenied},
		{name: "unknown role", ctx: admin(t), player: target, roles: []string{"superuser"}, want: connect.CodeInvalidArgument},
		{name: "role names are exact", ctx: admin(t), player: target, roles: []string{"Admin"}, want: connect.CodeInvalidArgument},
		{name: "invalid player", ctx: admin(t), player: "nobody", roles: []string{"host"}, want: connect.CodeInvalidArgument},
	} {
		t.Run(test.name, func(t *testing.T) {
			before := roleChanges(t, s, test.player)
			_, err := setRoles(test.ctx, s, test.player, test.roles...)
			if test.want == 0 {
				must(t, err)
				return
			}
			code(t, err, test.want)
			if after := roleChanges(t, s, test.player); len(after) != len(before) {
				t.Fatalf("a rejected change reached the audit log: %+v", after)
			}
		})
	}

	_, err = s.SetPlayerRoles(admin(t), connect.NewRequest(&v1.SetPlayerRolesRequest{
		Uuid: target, Roles: []string{"host"}, Reason: strings.Repeat("x", maxRoleReason+1),
	}))
	code(t, err, connect.CodeInvalidArgument)
	_, err = s.SetPlayerRoles(admin(t), connect.NewRequest(&v1.SetPlayerRolesRequest{
		Uuid: target, Roles: []string{"host"}, Reason: "line\nbreak",
	}))
	code(t, err, connect.CodeInvalidArgument)

	for name, ctx := range map[string]context.Context{
		"moderator": webPlayer(t, friendID), "lobby": lobby(t), "anonymous": asRole(t.Context(), "anonymous", ""),
	} {
		_, err := s.ListStaff(ctx, connect.NewRequest(&v1.ListStaffRequest{}))
		if connect.CodeOf(err) != connect.CodePermissionDenied {
			t.Fatalf("%s listed staff: %v", name, err)
		}
	}
	_, err = s.ListStaff(admin(t), connect.NewRequest(&v1.ListStaffRequest{Role: "superuser"}))
	code(t, err, connect.CodeInvalidArgument)
}

// A role written without the index, or an index entry whose profile lost its
// roles, must not surface a player with no roles.
func TestListStaffTrustsTheProfile(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	_, err := setRoles(admin(t), s, ownerID, "moderator")
	must(t, err)
	must(t, s.store.Write(t.Context(), func(tx transaction) error {
		profile, _, err := get[*v1.PlayerProfile](tx, players, ownerID)
		if err != nil {
			return err
		}
		profile.Roles = []string{"retired"}
		return put(tx, players, ownerID, profile.Plan, profile)
	}))
	if listed := staff(t, admin(t), s, ""); len(listed) != 0 {
		t.Fatalf("stale index entry listed %v", listed)
	}
}

func TestRoleProceduresNeedAnOperatorToken(t *testing.T) {
	t.Parallel()
	for _, procedure := range []string{
		nexusv1connect.PlayerServiceSetPlayerRolesProcedure, nexusv1connect.PlayerServiceListStaffProcedure,
	} {
		if !procedureAllowed(platform.Claims{Role: "admin", Subject: "admin:ops"}, procedure, nil) {
			t.Errorf("%s refused an operator token", procedure)
		}
		for _, role := range []string{"lobby", "proxy", "server", "agent", "moderator"} {
			if procedureAllowed(platform.Claims{Role: role, Subject: role + ":x"}, procedure, nil) {
				t.Errorf("%s accepted a %s token", procedure, role)
			}
		}
	}
}
