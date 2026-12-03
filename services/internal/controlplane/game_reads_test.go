package controlplane

import (
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/HynixCorp/nexus/services/internal/preferences"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestGameReadCredential(t *testing.T) {
	for _, kind := range []api.ServerKind{api.KindMinigame, api.KindCustomGame} {
		t.Run(string(kind), func(t *testing.T) {
			cr := credentialServer("game-read", kind, api.PersistenceEphemeral)
			cr.Spec.GameType, cr.Spec.Fleet = "bridge", "bridge-default"
			s, bus := testService(t, cr)
			s.config.GameServerReads = true
			s.config.OfficialModeration = false
			bus.locations = map[string]string{ownerID: cr.Name, friendID: "other"}
			public, private, err := ed25519.GenerateKey(nil)
			must(t, err)
			s.UseCredentialIssuance(private, nil)
			t.Cleanup(s.credentials.queue.ShutDown)
			must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(cr)))
			var secret core.Secret
			must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-token-" + cr.Name}, &secret))
			token := string(secret.Data[lobbyToken])

			cfg, err := economy.LoadConfig("")
			must(t, err)
			econ := economy.NewService(cfg, economy.NewMemoryStore())
			mux := http.NewServeMux()
			mux.Handle("/", s.Handler(public, nil))
			mux.Handle(econ.Handler(public, s, quietLogger()))
			mux.Handle(preferences.Handler(preferences.NewMemoryStore(), public, s, econ.ExtraSavedKitLayouts, quietLogger()))
			path, handler := moderation.NewHandler(moderation.NewMemoryStore(), public, quietLogger(), s)
			mux.Handle(path, handler)
			server := httptest.NewServer(mux)
			t.Cleanup(server.Close)

			wallet := nexusv1connect.NewEconomyServiceClient(server.Client(), server.URL)
			_, err = wallet.GetWallet(t.Context(), bearer(&v1.GetWalletRequest{PlayerUuid: ownerID}, token))
			must(t, err)
			_, err = wallet.GetInventory(t.Context(), bearer(&v1.GetInventoryRequest{PlayerUuid: ownerID}, token))
			must(t, err)
			_, err = wallet.GetLoadout(t.Context(), bearer(&v1.GetLoadoutRequest{PlayerUuid: friendID}, token))
			code(t, err, connect.CodePermissionDenied)
			_, err = wallet.EquipItem(t.Context(), bearer(&v1.EquipItemRequest{PlayerUuid: ownerID, ItemId: "ember-burst"}, token))
			code(t, err, connect.CodePermissionDenied)

			players := nexusv1connect.NewPlayerServiceClient(server.Client(), server.URL)
			_, err = players.GetPlayerRoles(t.Context(), bearer(&v1.GetPlayerRolesRequest{Uuids: []string{ownerID}}, token))
			must(t, err)
			_, err = players.GetPlayerRoles(t.Context(), bearer(&v1.GetPlayerRolesRequest{Uuids: []string{ownerID, friendID}}, token))
			code(t, err, connect.CodePermissionDenied)
			servers := nexusv1connect.NewServerServiceClient(server.Client(), server.URL)
			_, err = servers.StopServer(t.Context(), bearer(&v1.StopServerRequest{Id: cr.Name}, token))
			code(t, err, connect.CodePermissionDenied)

			mod := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)
			report := &v1.CreateReportRequest{ReporterUuid: ownerID, TargetUuid: friendID, ServerId: cr.Name,
				Category: v1.ReportCategory_REPORT_CATEGORY_CHAT, Message: "test report"}
			_, err = mod.CreateReport(t.Context(), bearer(report, token))
			code(t, err, connect.CodePermissionDenied)
			_, err = mod.GetActivePunishments(t.Context(), bearer(&v1.GetActivePunishmentsRequest{PlayerUuid: ownerID}, token))
			code(t, err, connect.CodePermissionDenied)

			prefs := nexusv1connect.NewPreferencesServiceClient(server.Client(), server.URL)
			_, err = prefs.PutPreference(t.Context(), bearer(&v1.PutPreferenceRequest{
				Scope: &v1.PreferenceScope{PlayerUuid: ownerID, Namespace: "bridge.hotbar"}, Data: []byte("123456"),
			}, token))
			must(t, err)
			_, err = prefs.ListPreferences(t.Context(), bearer(&v1.ListPreferencesRequest{
				Scope: &v1.PreferenceScope{PlayerUuid: friendID, Namespace: "bridge.hotbar"},
			}, token))
			code(t, err, connect.CodePermissionDenied)
			_, err = prefs.PutPreference(t.Context(), bearer(&v1.PutPreferenceRequest{
				Scope: &v1.PreferenceScope{PlayerUuid: friendID, Namespace: "bridge.hotbar"}, Data: []byte("654321"),
			}, token))
			code(t, err, connect.CodePermissionDenied)

			// Moderation is independent of the read scope and checks the server kind.
			s.config.OfficialModeration = true
			_, err = mod.CreateReport(t.Context(), bearer(report, token))
			if kind == api.KindMinigame {
				must(t, err)
			} else {
				code(t, err, connect.CodePermissionDenied)
			}
			s.config.GameServerReads = false
			_, err = prefs.ListPreferences(t.Context(), bearer(&v1.ListPreferencesRequest{
				Scope: &v1.PreferenceScope{PlayerUuid: ownerID, Namespace: "bridge.hotbar"},
			}, token))
			code(t, err, connect.CodePermissionDenied)
			s.config.OfficialModeration = false
			_, err = wallet.GetWallet(t.Context(), bearer(&v1.GetWalletRequest{PlayerUuid: ownerID}, token))
			code(t, err, connect.CodePermissionDenied)
		})
	}
}

func TestOfficialPersistentGameReadCredential(t *testing.T) {
	official := credentialServer("realm", api.KindPersistent, api.PersistenceSnapshot)
	official.Spec.OwnerUUID, official.Spec.GameType = "", "prison"
	official.Annotations = map[string]string{managedAnnotation: "true", workload.OfficialRealmAnnotation: "prison-one"}
	playerOwned := credentialServer("hosted", api.KindPersistent, api.PersistenceSnapshot)
	playerOwned.Spec.GameType = "prison"
	// The owner's UUID takes precedence even if a resource has an official marker.
	playerOwned.Annotations = official.Annotations
	s, bus := testService(t, official, playerOwned)
	s.config.GameServerReads = true
	bus.locations = map[string]string{ownerID: official.Name, friendID: playerOwned.Name}
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, SharedSnapshotIssuer{AccessKeyID: "test", SecretAccessKey: "test"})
	t.Cleanup(s.credentials.queue.ShutDown)
	tokens := make(map[string]string)
	for _, cr := range []*api.MinecraftServer{official, playerOwned} {
		must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(cr)))
		var secret core.Secret
		must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-token-" + cr.Name}, &secret))
		tokens[cr.Name] = string(secret.Data[lobbyToken])
	}

	cfg, err := economy.LoadConfig("")
	must(t, err)
	econ := economy.NewService(cfg, economy.NewMemoryStore())
	mux := http.NewServeMux()
	mux.Handle("/", s.Handler(public, nil))
	mux.Handle(econ.Handler(public, s, quietLogger()))
	mux.Handle(preferences.Handler(preferences.NewMemoryStore(), public, s, econ.ExtraSavedKitLayouts, quietLogger()))
	server := httptest.NewServer(mux)
	defer server.Close()

	wallet := nexusv1connect.NewEconomyServiceClient(server.Client(), server.URL)
	prefs := nexusv1connect.NewPreferencesServiceClient(server.Client(), server.URL)
	roles := nexusv1connect.NewPlayerServiceClient(server.Client(), server.URL)
	read := func(token, player, namespace string) error {
		_, err := prefs.ListPreferences(t.Context(), bearer(&v1.ListPreferencesRequest{
			Scope: &v1.PreferenceScope{PlayerUuid: player, Namespace: namespace},
		}, token))
		return err
	}
	token := tokens[official.Name]
	_, err = wallet.GetLoadout(t.Context(), bearer(&v1.GetLoadoutRequest{PlayerUuid: ownerID}, token))
	must(t, err)
	_, err = roles.GetPlayerRoles(t.Context(), bearer(&v1.GetPlayerRolesRequest{Uuids: []string{ownerID}}, token))
	must(t, err)
	must(t, read(token, ownerID, "prison.hotbar"))
	code(t, read(token, ownerID, "kitpvp.hotbar"), connect.CodePermissionDenied)
	code(t, read(token, friendID, "prison.hotbar"), connect.CodePermissionDenied)
	_, err = wallet.GetLoadout(t.Context(), bearer(&v1.GetLoadoutRequest{PlayerUuid: friendID}, token))
	code(t, err, connect.CodePermissionDenied)
	_, err = roles.GetPlayerRoles(t.Context(), bearer(&v1.GetPlayerRolesRequest{Uuids: []string{friendID}}, token))
	code(t, err, connect.CodePermissionDenied)

	_, err = wallet.GetLoadout(t.Context(), bearer(&v1.GetLoadoutRequest{PlayerUuid: friendID}, tokens[playerOwned.Name]))
	code(t, err, connect.CodePermissionDenied)
	code(t, read(tokens[playerOwned.Name], friendID, "prison.hotbar"), connect.CodePermissionDenied)
}

func TestIssuedLobbyActorPresence(t *testing.T) {
	lobby := credentialServer("actor-lobby", api.KindLobby, api.PersistenceEphemeral)
	s, bus := testService(t, lobby)
	bus.locations = map[string]string{ownerID: lobby.Name, friendID: "second-lobby"}
	claims := platform.Claims{Role: "lobby", Subject: "server:" + lobby.Name, ServerUID: string(lobby.UID)}
	for _, actor := range []string{ownerID, friendID, otherID} {
		for _, req := range []any{
			&v1.CreateServerRequest{ActorUuid: actor}, &v1.UpdateServerRequest{ActorUuid: actor},
			&v1.DeleteServerRequest{ActorUuid: actor}, &v1.StartServerRequest{ActorUuid: actor},
			&v1.StopServerRequest{ActorUuid: actor}, &v1.AddCustomDomainRequest{ActorUuid: actor},
			&v1.EnqueueRequest{Players: []*v1.PlayerRef{{Uuid: actor}, {Uuid: friendID}}},
			&v1.GetTicketRequest{PlayerUuid: actor}, &v1.DequeueRequest{PlayerUuid: actor},
			&v1.GetPartyRequest{PlayerUuid: actor}, &v1.InviteToPartyRequest{LeaderUuid: actor},
			&v1.AcceptPartyInviteRequest{PlayerUuid: actor}, &v1.LeavePartyRequest{PlayerUuid: actor},
			&v1.GetProfileRequest{Uuid: actor}, &v1.GetStatsRequest{Uuid: actor},
			&v1.ListServersRequest{ViewerUuid: actor}, &v1.ListTemplatesRequest{ViewerUuid: actor},
		} {
			err := s.checkLobbyActor(claims, req)
			if actor == ownerID {
				must(t, err)
			} else if connect.CodeOf(err) != connect.CodePermissionDenied {
				t.Fatalf("%T for absent actor: got %v", req, err)
			}
		}
	}
	// Verify the generated Connect service invokes the same guard.
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	token, err := platform.SignToken(private, claims)
	must(t, err)
	server := httptest.NewServer(s.Handler(public, nil))
	defer server.Close()
	rpc := nexusv1connect.NewPlayerServiceClient(server.Client(), server.URL)
	_, err = rpc.GetProfile(t.Context(), bearer(&v1.GetProfileRequest{Uuid: ownerID}, token))
	must(t, err)
	_, err = rpc.GetProfile(t.Context(), bearer(&v1.GetProfileRequest{Uuid: friendID}, token))
	code(t, err, connect.CodePermissionDenied)
}
