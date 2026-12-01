package controlplane

import (
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/InfinityZ25/nexus/services/internal/moderation"
	"github.com/InfinityZ25/nexus/services/internal/platform"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// TestMountedModerationAcceptsIssuedWorkloadCredentials serves the moderation
// handler behind the control plane's guard, as the control-plane binary does,
// and calls it with the credentials the control plane issues to workloads.
func TestMountedModerationAcceptsIssuedWorkloadCredentials(t *testing.T) {
	t.Parallel()
	world := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	hub := credentialServer("lobby-1", api.KindLobby, api.PersistenceEphemeral)
	s, _ := testService(t, world, hub)
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, nil)
	t.Cleanup(s.credentials.queue.ShutDown)
	issued := func(cr *api.MinecraftServer) string {
		t.Helper()
		must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(cr)))
		var secret core.Secret
		must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-token-" + cr.Name}, &secret))
		return string(secret.Data[lobbyToken])
	}
	worldToken, lobbyTokenValue := issued(world), issued(hub)

	mux := http.NewServeMux()
	path, handler := moderation.NewHandler(moderation.NewMemoryStore(), public, quietLogger(), s)
	mux.Handle(path, s.GuardModerationRPC(public, handler))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	rpc := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)

	sign := func(claims platform.Claims) string {
		t.Helper()
		claims.ExpiresAt = time.Now().Add(time.Minute).Unix()
		token, err := platform.SignToken(private, claims)
		must(t, err)
		return token
	}
	staff := sign(platform.Claims{Role: "admin", Subject: "admin:test"})
	_, err = rpc.IssuePunishment(t.Context(), bearer(&v1.IssuePunishmentRequest{
		PlayerUuid: friendID, Kind: v1.PunishmentKind_PUNISHMENT_KIND_MUTE, Reason: "spam",
	}, staff))
	must(t, err)

	enforce := func(token, serverID string) error {
		reply, err := rpc.GetActivePunishments(t.Context(), bearer(&v1.GetActivePunishmentsRequest{PlayerUuid: friendID}, token))
		if err != nil {
			return err
		}
		if len(reply.Msg.Punishments) != 1 || reply.Msg.Punishments[0].Kind != v1.PunishmentKind_PUNISHMENT_KIND_MUTE {
			t.Fatalf("backend did not see the mute it must enforce: %v", reply.Msg)
		}
		_, err = rpc.CreateReport(t.Context(), bearer(&v1.CreateReportRequest{
			ReporterUuid: ownerID, TargetUuid: friendID, Category: v1.ReportCategory_REPORT_CATEGORY_CHAT,
			Message: "spamming", ServerId: serverID,
		}, token))
		return err
	}
	// A persistent world and a lobby can read mutes and file reports with their issued tokens.
	must(t, enforce(worldToken, world.Name))
	must(t, enforce(lobbyTokenValue, hub.Name))

	// Nothing else in the moderation API is open to a workload.
	for _, token := range []string{worldToken, lobbyTokenValue} {
		_, err = rpc.IssuePunishment(t.Context(), bearer(&v1.IssuePunishmentRequest{
			PlayerUuid: otherID, Kind: v1.PunishmentKind_PUNISHMENT_KIND_BAN, Reason: "abuse",
		}, token))
		code(t, err, connect.CodePermissionDenied)
		_, err = rpc.History(t.Context(), bearer(&v1.HistoryRequest{PlayerUuid: friendID}, token))
		code(t, err, connect.CodePermissionDenied)
		_, err = rpc.ListReports(t.Context(), bearer(&v1.ListReportsRequest{}, token))
		code(t, err, connect.CodePermissionDenied)
		_, err = rpc.FindAlts(t.Context(), bearer(&v1.FindAltsRequest{PlayerUuid: friendID}, token))
		code(t, err, connect.CodePermissionDenied)
		_, err = rpc.SendStaffChat(t.Context(), bearer(&v1.SendStaffChatRequest{Message: "hello"}, token))
		code(t, err, connect.CodePermissionDenied)
	}

	// A token bound to another incarnation, or to no MinecraftServer, is rejected.
	for name, claims := range map[string]platform.Claims{
		"replaced object": {Role: "server", Subject: "server:" + world.Name, ServerUID: "an-earlier-uid"},
		"wrong role":      {Role: "lobby", Subject: "server:" + world.Name, ServerUID: string(world.UID)},
		"unknown server":  {Role: "server", Subject: "server:missing", ServerUID: "uid"},
	} {
		if err := enforce(sign(claims), world.Name); connect.CodeOf(err) != connect.CodeUnauthenticated {
			t.Fatalf("%s: %v", name, err)
		}
	}
	// Deleting the world invalidates its token.
	must(t, s.kube.Delete(t.Context(), kubeServer(t, s, world.Name)))
	if err := enforce(worldToken, world.Name); connect.CodeOf(err) != connect.CodeUnauthenticated {
		t.Fatalf("token outlived its MinecraftServer: %v", err)
	}
	if _, err := rpc.GetActivePunishments(t.Context(), bearer(&v1.GetActivePunishmentsRequest{PlayerUuid: friendID}, lobbyTokenValue)); err != nil {
		t.Fatalf("another workload's token stopped working: %v", err)
	}
}
