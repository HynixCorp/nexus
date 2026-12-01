package controlplane

import (
	"context"
	"crypto/ed25519"
	"errors"
	"net/http/httptest"
	"slices"
	"testing"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/InfinityZ25/nexus/services/internal/platform"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func credentialServer(id string, kind api.ServerKind, mode api.PersistenceMode) *api.MinecraftServer {
	cr := &api.MinecraftServer{
		ObjectMeta: metav1.ObjectMeta{Name: id, Namespace: "nexus", UID: types.UID(id + "-uid")},
		Spec:       api.MinecraftServerSpec{ServerID: id, Kind: kind, Persistence: api.PersistenceSpec{Mode: mode}},
	}
	if kind == api.KindPersistent {
		cr.Spec.OwnerUUID = ownerID
	}
	return cr
}

func TestInformerIssuesOnlyNeededCredentials(t *testing.T) {
	t.Parallel()
	lobby := credentialServer("lobby-fleet-member", api.KindLobby, api.PersistenceEphemeral)
	world := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	game := credentialServer("minigame", api.KindMinigame, api.PersistenceEphemeral)
	s, _ := testService(t, lobby, world, game)
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, SharedSnapshotIssuer{AccessKeyID: "writer", SecretAccessKey: "s3-secret"})
	queue := s.credentials.queue
	t.Cleanup(queue.ShutDown)
	events := s.ServerEvents(t.Context())
	for _, cr := range []*api.MinecraftServer{lobby, world, game} {
		events.OnAdd(cr, false)
	}
	if queue.Len() != 2 {
		t.Fatalf("expected two eligible informer events, got %d", queue.Len())
	}
	for range 2 {
		key, _ := queue.Get()
		must(t, s.reconcileCredentials(t.Context(), key))
		queue.Done(key)
	}
	for _, test := range []struct {
		cr        *api.MinecraftServer
		tokenRole string
		snapshot  bool
	}{
		{lobby, "lobby", false},
		{world, "server", true},
		{game, "", false},
	} {
		var token, storage core.Secret
		tokenKey := client.ObjectKey{Namespace: test.cr.Namespace, Name: "nexus-token-" + test.cr.Name}
		storageKey := client.ObjectKey{Namespace: test.cr.Namespace, Name: "nexus-snapshot-" + test.cr.Name}
		if err := s.kube.Get(t.Context(), tokenKey, &token); test.tokenRole != "" {
			must(t, err)
			assertSecretOwner(t, &token, test.cr)
			claims, err := platform.VerifyToken(public, string(token.Data[lobbyToken]), s.now())
			must(t, err)
			if claims.Role != test.tokenRole || claims.Subject != "server:"+test.cr.Name || claims.ServerUID != string(test.cr.UID) {
				t.Fatalf("incorrect token claims: %#v", claims)
			}
		} else if !kerrors.IsNotFound(err) {
			t.Fatalf("unexpected token Secret for %s: %v", test.cr.Name, err)
		}
		if err := s.kube.Get(t.Context(), storageKey, &storage); test.snapshot {
			must(t, err)
			assertSecretOwner(t, &storage, test.cr)
			if string(storage.Data[accessKey]) != "writer" || string(storage.Data[secretKey]) != "s3-secret" {
				t.Fatal("missing shared writer in issued Secret")
			}
		} else if !kerrors.IsNotFound(err) {
			t.Fatalf("unexpected snapshot Secret for %s: %v", test.cr.Name, err)
		}
	}
}

func assertSecretOwner(t *testing.T, secret *core.Secret, cr *api.MinecraftServer) {
	t.Helper()
	refs := secret.OwnerReferences
	if len(refs) != 1 || refs[0].UID != cr.UID || refs[0].Name != cr.Name || refs[0].Kind != "MinecraftServer" ||
		refs[0].APIVersion != api.GroupVersion.String() {
		t.Fatalf("%s owner references = %v", secret.Name, refs)
	}
}

type fakeRevokingIssuer struct {
	issued, revoked int
	failRevoke      bool
}

func (i *fakeRevokingIssuer) provider() string { return "test" }
func (i *fakeRevokingIssuer) Issue(context.Context, *api.MinecraftServer) (SnapshotCredentials, error) {
	i.issued++
	return SnapshotCredentials{"scoped-key", "scoped-secret"}, nil
}
func (i *fakeRevokingIssuer) Revoke(context.Context, *api.MinecraftServer) error {
	i.revoked++
	if i.failRevoke {
		return errors.New("provider unavailable")
	}
	return nil
}

func TestScopedCredentialReconcileAndDelete(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	key := client.ObjectKeyFromObject(cr)
	s, _ := testService(t, cr)
	issuer := &fakeRevokingIssuer{failRevoke: true}
	s.UseCredentialIssuance(nil, issuer)
	t.Cleanup(s.credentials.queue.ShutDown)
	must(t, s.reconcileCredentials(t.Context(), key))
	must(t, s.reconcileCredentials(t.Context(), key))
	cr = kubeServer(t, s, key.Name)
	if issuer.issued != 1 || !slices.Contains(cr.Finalizers, iamCleanup) {
		t.Fatalf("issue count %d and finalizers %v", issuer.issued, cr.Finalizers)
	}
	must(t, s.kube.Delete(t.Context(), cr))
	if err := s.reconcileCredentials(t.Context(), key); err == nil {
		t.Fatal("provider failure stopped blocking deletion")
	}
	issuer.failRevoke = false
	must(t, s.reconcileCredentials(t.Context(), key))
	if err := s.kube.Get(t.Context(), key, cr); !kerrors.IsNotFound(err) || issuer.revoked != 2 {
		t.Fatalf("deletion result %v, provider revocations %d", err, issuer.revoked)
	}
}

func bearer[T any](msg *T, token string) *connect.Request[T] {
	req := connect.NewRequest(msg)
	req.Header().Set("Authorization", "Bearer "+token)
	return req
}

func TestOwnedWorldTokenMutations(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	world := create(t, s, ownerID, "World", v1.Visibility_VISIBILITY_PRIVATE)
	other := create(t, s, friendID, "Another World", v1.Visibility_VISIBILITY_PUBLIC)
	cr := kubeServer(t, s, world.Id)
	cr.UID = "uid-world"
	must(t, s.kube.Update(t.Context(), cr))
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	token, err := platform.SignToken(private, platform.Claims{Role: "server", Subject: "server:" + world.Id, ServerUID: string(cr.UID)})
	must(t, err)
	httpServer := httptest.NewServer(s.Handler(public, nil))
	t.Cleanup(httpServer.Close)
	rpc := nexusv1connect.NewServerServiceClient(httpServer.Client(), httpServer.URL)
	_, err = rpc.GetServer(t.Context(), bearer(&v1.GetServerRequest{Id: world.Id}, token))
	must(t, err)
	_, err = rpc.GetServer(t.Context(), bearer(&v1.GetServerRequest{Id: other.Id}, token))
	code(t, err, connect.CodePermissionDenied)
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: other.Id, ActorUuid: friendID}, token))
	code(t, err, connect.CodePermissionDenied)
	_, err = rpc.StartServer(t.Context(), bearer(&v1.StartServerRequest{Id: world.Id, ActorUuid: ownerID}, token))
	code(t, err, connect.CodePermissionDenied)
	// The world's own token cannot assert its owner's UUID to change the roster.
	// Roster changes come from a lobby, proxy or web session that authenticated the player.
	roster := func(change *v1.UpdateServerRequest) error {
		change.Id, change.ActorUuid = world.Id, ownerID
		_, err := s.UpdateServer(lobby(t), connect.NewRequest(change))
		return err
	}
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: ownerID, AddMemberUuids: []string{friendID}}, token))
	code(t, err, connect.CodePermissionDenied)
	must(t, roster(&v1.UpdateServerRequest{AddMemberUuids: []string{friendID}}))
	motd := "Owners and co-owners can edit this"
	update := func(actor string) error {
		_, err := rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: actor, Motd: &motd}, token))
		return err
	}
	code(t, update(friendID), connect.CodePermissionDenied)
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: ownerID, AddAdminMemberUuids: []string{friendID}}, token))
	code(t, err, connect.CodePermissionDenied)
	code(t, roster(&v1.UpdateServerRequest{AddAdminMemberUuids: []string{otherID}}), connect.CodeFailedPrecondition)
	must(t, roster(&v1.UpdateServerRequest{AddAdminMemberUuids: []string{friendID}}))
	// The token may act for an owner or administrator only while the proxy reports them on this world.
	code(t, update(ownerID), connect.CodePermissionDenied)
	bus.mu.Lock()
	bus.locations = map[string]string{ownerID: world.Id, friendID: world.Id}
	bus.mu.Unlock()
	must(t, update(ownerID))
	must(t, update(friendID))
	_, err = rpc.StopServer(t.Context(), bearer(&v1.StopServerRequest{Id: world.Id, ActorUuid: friendID}, token))
	must(t, err)
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: friendID, AddMemberUuids: []string{otherID}}, token))
	code(t, err, connect.CodePermissionDenied)
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: friendID, RemoveAdminMemberUuids: []string{friendID}}, token))
	code(t, err, connect.CodePermissionDenied)
	_, err = rpc.UpdateServer(t.Context(), bearer(&v1.UpdateServerRequest{Id: world.Id, ActorUuid: ownerID, RemoveMemberUuids: []string{friendID}}, token))
	code(t, err, connect.CodePermissionDenied)
	must(t, roster(&v1.UpdateServerRequest{RemoveMemberUuids: []string{friendID}}))
	code(t, update(friendID), connect.CodePermissionDenied)
	must(t, s.kube.Delete(t.Context(), cr))
	_, err = rpc.GetServer(t.Context(), bearer(&v1.GetServerRequest{Id: world.Id}, token))
	code(t, err, connect.CodeUnauthenticated)
}
