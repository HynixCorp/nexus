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
	"github.com/HynixCorp/nexus/services/internal/preferences"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestGameReadCredential(t *testing.T) {
	for _, kind := range []api.ServerKind{api.KindMinigame, api.KindCustomGame} {
		t.Run(string(kind), func(t *testing.T) {
			cr := credentialServer("game-read", kind, api.PersistenceEphemeral)
			cr.Spec.GameType = "bridge"
			s, bus := testService(t, cr)
			s.config.GameServerReads = true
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
			mux.Handle(path, s.GuardModerationRPC(public, handler))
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

			// Independently enabling moderation preserves the existing report grant.
			s.config.PaperModeration = true
			_, err = mod.CreateReport(t.Context(), bearer(report, token))
			must(t, err)
			s.config.GameServerReads = false
			_, err = prefs.ListPreferences(t.Context(), bearer(&v1.ListPreferencesRequest{
				Scope: &v1.PreferenceScope{PlayerUuid: ownerID, Namespace: "bridge.hotbar"},
			}, token))
			code(t, err, connect.CodePermissionDenied)
			s.config.PaperModeration = false
			_, err = wallet.GetWallet(t.Context(), bearer(&v1.GetWalletRequest{PlayerUuid: ownerID}, token))
			code(t, err, connect.CodePermissionDenied)
		})
	}
}
