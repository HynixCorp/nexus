package progression

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
)

type testGuard struct {
	current  bool
	present  string
	gameRead bool
}

func (g testGuard) CurrentWorkload(_ context.Context, _ platform.Claims) bool { return g.current }

func (g testGuard) GameReadWorkload(context.Context, platform.Claims) (string, string, bool) {
	return "bridge", "", g.gameRead
}

func (g testGuard) PlayerOnWorkload(_ platform.Claims, id string) bool { return id == g.present }

func TestWorkloadPrivateProfile(t *testing.T) {
	s, _, at := testService(t, NewMemoryStore(), nil)
	ctx := as(t, "lobby")
	for _, id := range []string{alice, bob} {
		_, err := s.SetProgressionPrivacy(ctx, connect.NewRequest(&v1.SetProgressionPrivacyRequest{ActorUuid: id, Private: true}))
		require.NoError(t, err)
	}
	key, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	token, err := platform.SignToken(private, platform.Claims{Role: "server", Subject: "server:bridge-one",
		ServerUID: "47d08bdd-a967-4f73-8d24-6c48b16f43a4", IssuedAt: at.Unix(), ExpiresAt: at.Add(time.Hour).Unix()})
	require.NoError(t, err)
	for _, tc := range []struct {
		name          string
		guard         testGuard
		enabled       bool
		actor, target string
		want          connect.Code
	}{
		{name: "present own player", guard: testGuard{true, alice, true}, enabled: true, actor: alice, target: alice},
		{name: "actor cannot override the target", guard: testGuard{true, alice, true}, enabled: true, actor: alice, target: bob, want: connect.CodeNotFound},
		{name: "stale player location", guard: testGuard{true, bob, true}, enabled: true, actor: alice, target: alice, want: connect.CodeNotFound},
		{name: "stale credential", guard: testGuard{false, alice, true}, enabled: true, actor: alice, target: alice, want: connect.CodeUnauthenticated},
		{name: "persistent workload", guard: testGuard{true, alice, false}, enabled: true, actor: alice, target: alice, want: connect.CodeNotFound},
		{name: "optional reads disabled", guard: testGuard{true, alice, true}, actor: alice, target: alice, want: connect.CodeNotFound},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, handler := s.Handler(key, tc.guard, tc.enabled, nil)
			server := httptest.NewServer(handler)
			t.Cleanup(server.Close)
			client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
			req := connect.NewRequest(&v1.GetProgressionProfileRequest{ActorUuid: tc.actor, PlayerUuid: tc.target})
			req.Header().Set("Authorization", "Bearer "+token)
			response, err := client.GetProgressionProfile(t.Context(), req)
			if tc.want != 0 {
				require.Equal(t, tc.want, connect.CodeOf(err), err)
				return
			}
			require.NoError(t, err)
			require.True(t, response.Msg.Profile.Private)
			change := connect.NewRequest(&v1.SetProgressionPrivacyRequest{ActorUuid: tc.actor})
			change.Header().Set("Authorization", "Bearer "+token)
			_, err = client.SetProgressionPrivacy(t.Context(), change)
			require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err))
		})
	}
}

func TestIssuedLobbyCanOnlyActForPresentPlayer(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, nil)
		key, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		token, err := platform.SignToken(private, platform.Claims{Role: "lobby", Subject: "server:lobby-one",
			ServerUID: "lobby-uid", IssuedAt: at.Unix(), ExpiresAt: at.Add(time.Hour).Unix()})
		require.NoError(t, err)
		_, handler := s.Handler(key, testGuard{current: true, present: alice}, true, nil)
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
		for _, tc := range []struct {
			id   string
			want connect.Code
		}{{alice, 0}, {bob, connect.CodePermissionDenied}} {
			req := connect.NewRequest(&v1.SetProgressionPrivacyRequest{ActorUuid: tc.id, Private: true})
			req.Header().Set("Authorization", "Bearer "+token)
			_, err := client.SetProgressionPrivacy(t.Context(), req)
			if tc.want == 0 {
				require.NoError(t, err)
			} else {
				require.Equal(t, tc.want, connect.CodeOf(err), err)
			}
		}
	})
}
