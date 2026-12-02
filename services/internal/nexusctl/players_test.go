package nexusctl

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const staffUUID = "b9da4a27-e79e-45ef-a94c-7024e06503e9"

// testPlayers records the last role change it received.
type testPlayers struct {
	nexusv1connect.UnimplementedPlayerServiceHandler
	set *v1.SetPlayerRolesRequest
}

func (p *testPlayers) GetProfile(_ context.Context, req *connect.Request[v1.GetProfileRequest]) (*connect.Response[v1.GetProfileResponse], error) {
	return connect.NewResponse(&v1.GetProfileResponse{Profile: &v1.PlayerProfile{
		Uuid: req.Msg.Uuid, Name: "CedarFox", Plan: "plus", Roles: []string{"admin", "moderator"},
	}}), nil
}

func (p *testPlayers) SetPlayerRoles(_ context.Context, req *connect.Request[v1.SetPlayerRolesRequest]) (*connect.Response[v1.SetPlayerRolesResponse], error) {
	if req.Header().Get("Authorization") != "Bearer test-token" {
		return nil, connect.NewError(connect.CodeUnauthenticated, nil)
	}
	p.set = req.Msg
	return connect.NewResponse(&v1.SetPlayerRolesResponse{Profile: &v1.PlayerProfile{
		Uuid: req.Msg.Uuid, Plan: "free", Roles: req.Msg.Roles,
	}}), nil
}

func (p *testPlayers) ListStaff(_ context.Context, req *connect.Request[v1.ListStaffRequest]) (*connect.Response[v1.ListStaffResponse], error) {
	if req.Msg.Role != "moderator" {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	changed := timestamppb.New(time.Date(2026, 12, 1, 9, 30, 0, 0, time.UTC))
	return connect.NewResponse(&v1.ListStaffResponse{Staff: []*v1.StaffMember{
		{Uuid: staffUUID, Name: "CedarFox", Roles: []string{"admin", "moderator"}, UpdatedAt: changed, UpdatedBy: "admin:ops"},
	}}), nil
}

func playerAPI(t *testing.T) *testPlayers {
	t.Helper()
	players := &testPlayers{}
	mux := http.NewServeMux()
	mux.Handle(nexusv1connect.NewPlayerServiceHandler(players))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	t.Setenv("NEXUS_TOKEN", "test-token")
	t.Setenv("NEXUS_CONTROLPLANE_URL", server.URL)
	return players
}

func run(t *testing.T, args ...string) (string, error) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	err := Run(t.Context(), args, &stdout, &stderr)
	return stdout.String(), err
}

func TestPlayerRoles(t *testing.T) {
	players := playerAPI(t)

	output, err := run(t, "players", "roles", "get", staffUUID)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"ROLES", staffUUID, "CedarFox", "plus", "admin,moderator"} {
		if !strings.Contains(output, want) {
			t.Errorf("get output %q missing %q", output, want)
		}
	}

	output, err = run(t, "players", "roles", "set", "-reason", "first owner", staffUUID, "owner,senior_moderator", "helper", "builder,media")
	if err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(players.set.Roles, []string{"owner", "senior_moderator", "helper", "builder", "media"}) {
		t.Fatalf("new catalog roles were not sent: %v", players.set)
	}

	output, err = run(t, "players", "roles", "set", "-reason", "first administrator", staffUUID, "admin,moderator", "host")
	if err != nil {
		t.Fatal(err)
	}
	if players.set.Uuid != staffUUID || players.set.Reason != "first administrator" ||
		!slices.Equal(players.set.Roles, []string{"admin", "moderator", "host"}) {
		t.Fatalf("unexpected request %v", players.set)
	}
	if !strings.Contains(output, "admin,moderator,host") {
		t.Errorf("set output %q does not show the new roles", output)
	}

	output, err = run(t, "players", "roles", "set", "-clear", staffUUID)
	if err != nil {
		t.Fatal(err)
	}
	if len(players.set.Roles) != 0 || !strings.Contains(output, "-") {
		t.Fatalf("clear sent %v and printed %q", players.set, output)
	}

	players.set = nil
	for name, args := range map[string][]string{
		"roles without -clear": {"players", "roles", "set", staffUUID},
		"-clear with roles":    {"players", "roles", "set", "-clear", staffUUID, "host"},
		"missing player":       {"players", "roles", "set", "-clear"},
		"empty role":           {"players", "roles", "set", staffUUID, "admin,,host"},
		"unknown role":         {"players", "roles", "set", staffUUID, "admin,root"},
		"capitalized role":     {"players", "roles", "set", staffUUID, "Helper"},
		"get without player":   {"players", "roles", "get"},
		"unknown subcommand":   {"players", "roles"},
	} {
		if _, err := run(t, args...); err == nil {
			t.Errorf("%s: command succeeded", name)
		}
	}
	if players.set != nil {
		t.Fatalf("a rejected command reached the API: %v", players.set)
	}
}

func TestStaffList(t *testing.T) {
	playerAPI(t)
	output, err := run(t, "staff", "list", "-role", "moderator")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"CHANGED BY", staffUUID, "CedarFox", "admin,moderator", "2026-12-01T09:30:00Z", "admin:ops"} {
		if !strings.Contains(output, want) {
			t.Errorf("table output %q missing %q", output, want)
		}
	}
	output, err = run(t, "staff", "list", "-o", "json", "-role", "moderator")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(output, `"updatedBy"`) || !strings.Contains(output, staffUUID) {
		t.Errorf("unexpected JSON output %q", output)
	}
}
