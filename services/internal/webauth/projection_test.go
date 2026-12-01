package webauth

import (
	"context"
	"slices"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const otherPlayerUUID = "6f1c9a52-8f3e-4d55-9a9b-0d4b8e2f7c11"

func signedIn(player string) context.Context {
	session := &v1.WebSession{Player: &v1.PlayerRef{Uuid: player}, ExpiresAt: timestamppb.New(time.Now().Add(time.Minute))}
	return context.WithValue(context.Background(), sessionKey{}, session)
}

// TestBrowserRoleAdministration checks that the staff RPCs reach the control
// plane for signed-in players, which authorizes them by profile role.
func TestBrowserRoleAdministration(t *testing.T) {
	for _, tc := range []struct {
		name    string
		request connect.AnyRequest
	}{
		{"set roles", connect.NewRequest(&v1.SetPlayerRolesRequest{Uuid: otherPlayerUUID, Roles: []string{"moderator"}})},
		{"list staff", connect.NewRequest(&v1.ListStaffRequest{Role: "host"})},
	} {
		t.Run(tc.name, func(t *testing.T) {
			claims, handled, err := BrowserClaims(signedIn(playerUUID), tc.request)
			if !handled || err != nil || claims.Subject != "player:"+playerUUID || claims.Role != "player" {
				t.Fatalf("signed-in call = %+v, %v, %v", claims, handled, err)
			}
			if _, handled, err := BrowserClaims(context.Background(), tc.request); !handled || connect.CodeOf(err) != connect.CodeUnauthenticated {
				t.Fatalf("anonymous call = %v, %v", handled, err)
			}
		})
	}
}

// TestBrowserServerProjections checks which server fields reach a browser.
func TestBrowserServerProjections(t *testing.T) {
	server := func() *v1.Server {
		return &v1.Server{
			Id: "srv-test", OwnerUuid: playerUUID, AdminMemberUuids: []string{otherPlayerUUID},
			MemberUuids: []string{otherPlayerUUID}, Address: &v1.Address{Host: "internal.pod"},
			Tags:           []string{"internal", overQuotaTag, "staff-note"},
			PendingDomains: []*v1.PendingDomain{{Hostname: "play.example.net", VerificationToken: "proof"}},
		}
	}

	public := publicServer(server())
	if !slices.Equal(public.Tags, []string{overQuotaTag}) || len(public.PendingDomains) != 0 || public.OwnerUuid != "" {
		t.Fatalf("public projection = %v", public)
	}
	if tags := publicServer(&v1.Server{Tags: []string{"internal"}}).Tags; len(tags) != 0 {
		t.Fatalf("public projection kept tags %v", tags)
	}

	for _, tc := range []struct {
		name    string
		request any
		pending bool
	}{
		{"owner listing", &v1.ListServersRequest{OwnerUuid: playerUUID}, true},
		{"delegated admin update", &v1.UpdateServerRequest{ActorUuid: otherPlayerUUID}, true},
		{"member start", &v1.StartServerRequest{ActorUuid: "0b9f2c1e-7a8d-4c3b-9e6f-5a4d3c2b1a09"}, false},
		{"no actor", &v1.StopServerRequest{}, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			original := server()
			view := privateServer(original, browserActor(tc.request))
			if view.Address != nil || (len(view.PendingDomains) != 0) != tc.pending {
				t.Fatalf("private projection = %v", view)
			}
			if original.Address == nil || len(original.PendingDomains) != 1 {
				t.Fatal("projection modified the handler's server")
			}
		})
	}
}
