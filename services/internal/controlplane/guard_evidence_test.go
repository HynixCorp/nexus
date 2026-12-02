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
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestMountedGuardEvidenceRequiresOfficialWorkloadAndFreshPresence(t *testing.T) {
	fleet := credentialServer("fleet-arena", api.KindMinigame, api.PersistenceEphemeral)
	fleet.Spec.OwnerUUID, fleet.Spec.Fleet = "", "official"
	realm := credentialServer("official-realm", api.KindPersistent, api.PersistenceSnapshot)
	realm.Spec.OwnerUUID = ""
	realm.Annotations = map[string]string{managedAnnotation: "true", workload.OfficialRealmAnnotation: "realm"}
	arena := credentialServer("cup-moderation", api.KindMinigame, api.PersistenceEphemeral)
	arena.Annotations = map[string]string{managedAnnotation: "true"}
	arena.Spec.Settings = map[string]string{tournamentArenaSetting: arena.Name}
	unmanaged := credentialServer("cup-unmanaged", api.KindMinigame, api.PersistenceEphemeral)
	unmanaged.Spec.Settings = map[string]string{tournamentArenaSetting: unmanaged.Name}
	hosted := credentialServer("hosted", api.KindPersistent, api.PersistenceSnapshot)
	hosted.Annotations = realm.Annotations // Ownership wins over an official-looking marker.
	custom := credentialServer("custom", api.KindCustomGame, api.PersistenceEphemeral)
	s, bus := testService(t, fleet, realm, arena, unmanaged, hosted, custom)
	s.config.OfficialModeration = true
	bus.locations = map[string]string{ownerID: hosted.Name, friendID: fleet.Name}
	pub, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, SharedSnapshotIssuer{AccessKeyID: "test", SecretAccessKey: "test"})
	t.Cleanup(s.credentials.queue.ShutDown)
	path, handler := moderation.NewHandler(moderation.NewMemoryStore(), pub, quietLogger(), s)
	mux := http.NewServeMux()
	mux.Handle(path, handler)
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	rpc := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)

	for _, test := range []struct {
		cr       *api.MinecraftServer
		target   string
		location string
		want     connect.Code
	}{
		{hosted, ownerID, hosted.Name, connect.CodePermissionDenied},
		{custom, ownerID, custom.Name, connect.CodePermissionDenied},
		{fleet, friendID, "", connect.CodePermissionDenied},
		{fleet, friendID, fleet.Name, 0},
		{realm, friendID, realm.Name, 0},
		{arena, friendID, "", connect.CodePermissionDenied},
		{arena, friendID, arena.Name, 0},
		{unmanaged, friendID, unmanaged.Name, connect.CodePermissionDenied},
	} {
		t.Run(test.cr.Name+"/"+test.location, func(t *testing.T) {
			bus.locations[test.target] = test.location
			must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(test.cr)))
			var secret core.Secret
			must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: test.cr.Namespace, Name: "nexus-token-" + test.cr.Name}, &secret))
			resp, err := rpc.CreateReport(t.Context(), bearer(&v1.CreateReportRequest{
				TargetUuid: test.target, GuardEvidence: true,
				Category: v1.ReportCategory_REPORT_CATEGORY_CHEATING, Message: "reach VL=3",
			}, string(secret.Data[lobbyToken])))
			if test.want != 0 {
				code(t, err, test.want)
				return
			}
			must(t, err)
			if want := "[NexusGuard] [" + string(test.cr.Spec.Kind) + "] reach VL=3"; resp.Msg.Report.Message != want {
				t.Fatalf("message = %q, want %q", resp.Msg.Report.Message, want)
			}
		})
	}
}
