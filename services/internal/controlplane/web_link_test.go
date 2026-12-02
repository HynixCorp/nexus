package controlplane

import (
	"crypto/ed25519"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestMountedLinkCodeRequiresCurrentLobbyAndFreshPlayerPresence(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		first := credentialServer("lobby-first", api.KindLobby, api.PersistenceEphemeral)
		second := credentialServer("lobby-second", api.KindLobby, api.PersistenceEphemeral)
		s, bus := testServiceWith(t, store, first, second)
		bus.locations = map[string]string{ownerID: first.Name, friendID: second.Name}
		setLocation := func(player, lobby string) {
			bus.mu.Lock()
			defer bus.mu.Unlock()
			bus.locations[player] = lobby
		}
		public, private, err := ed25519.GenerateKey(nil)
		must(t, err)
		s.UseCredentialIssuance(private, nil)
		t.Cleanup(s.credentials.queue.ShutDown)
		issuedToken := func(lobby *api.MinecraftServer) string {
			t.Helper()
			must(t, s.reconcileCredentials(ctx, client.ObjectKeyFromObject(lobby)))
			var secret core.Secret
			must(t, s.kube.Get(ctx, client.ObjectKey{Namespace: lobby.Namespace, Name: "nexus-token-" + lobby.Name}, &secret))
			return string(secret.Data[lobbyToken])
		}
		firstToken, secondToken := issuedToken(first), issuedToken(second)
		unbound, err := platform.SignToken(private, platform.Claims{Role: "lobby", Subject: "server:" + first.Name})
		must(t, err)
		stale, err := platform.SignToken(private, platform.Claims{
			Role: "lobby", Subject: "server:" + first.Name, ServerUID: "retired-lobby",
		})
		must(t, err)
		_, signingKey, err := ed25519.GenerateKey(nil)
		must(t, err)
		var challenges webauth.ChallengeStore = webauth.NewMemoryStore()
		if pg, ok := store.(*postgresStore); ok {
			challenges, err = webauth.NewPostgresStore(ctx, pg.pool)
			must(t, err)
		}
		const origin = "http://localhost:5173"
		auth, err := webauth.New(webauth.Config{
			Origin: origin, SigningKey: signingKey, ServiceKey: public, Store: challenges,
			ValidateLinkIssuer: s.IsCurrentWebLinkIssuer, PlayerOnLobby: s.PlayerOnWorkload, Logger: quietLogger(),
		})
		must(t, err)
		_, handler := auth.Handler()
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		rpc := nexusv1connect.NewAuthServiceClient(server.Client(), server.URL)
		issue := func(token, player string) (string, error) {
			result, err := rpc.CreateLinkCode(ctx, bearer(&v1.CreateLinkCodeRequest{
				Player: &v1.PlayerRef{Uuid: player, Name: "LinkPlayer"},
			}, token))
			if err != nil {
				return "", err
			}
			return result.Msg.Code, nil
		}
		for _, tc := range []struct {
			name, token, player string
			want                connect.Code
		}{
			{"other lobby", firstToken, friendID, connect.CodePermissionDenied},
			{"offline", firstToken, uuid.NewString(), connect.CodePermissionDenied},
			{"unbound lobby", unbound, ownerID, connect.CodeUnauthenticated},
			{"retired lobby", stale, ownerID, connect.CodeUnauthenticated},
		} {
			t.Run(tc.name, func(t *testing.T) {
				_, err := issue(tc.token, tc.player)
				code(t, err, tc.want)
			})
		}

		raw, err := issue(firstToken, ownerID)
		must(t, err)
		redeem := func() (*connect.Response[v1.RedeemLinkCodeResponse], error) {
			req := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: raw})
			req.Header().Set("Origin", origin)
			return rpc.RedeemLinkCode(ctx, req)
		}
		session, err := redeem()
		must(t, err)
		if got := session.Msg.GetSession().GetPlayer().GetUuid(); got != ownerID {
			t.Fatalf("signed in %q, want %q", got, ownerID)
		}
		_, err = redeem()
		code(t, err, connect.CodeUnauthenticated)
		setLocation(ownerID, second.Name)
		_, err = issue(secondToken, ownerID)
		code(t, err, connect.CodeResourceExhausted)

		// One code already used the first lobby's allowance.
		for range 59 {
			id := uuid.NewString()
			setLocation(id, first.Name)
			_, err := issue(firstToken, id)
			must(t, err)
		}
		id := uuid.NewString()
		setLocation(id, first.Name)
		_, err = issue(firstToken, id)
		code(t, err, connect.CodeResourceExhausted)
		_, err = issue(secondToken, friendID)
		must(t, err)
	})
}
