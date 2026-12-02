package controlplane

import (
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"net/http/httptest"
	"slices"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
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
	limbo := credentialServer("limbo", api.KindLimbo, api.PersistenceEphemeral)
	s, _ := testService(t, lobby, world, game, limbo)
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, SharedSnapshotIssuer{AccessKeyID: "writer", SecretAccessKey: "s3-secret"})
	queue := s.credentials.queue
	t.Cleanup(queue.ShutDown)
	events := s.ServerEvents(t.Context())
	for _, cr := range []*api.MinecraftServer{lobby, world, game, limbo} {
		events.OnAdd(cr, false)
	}
	if queue.Len() != 3 {
		t.Fatalf("expected three eligible informer events, got %d", queue.Len())
	}
	for range 3 {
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
		{game, "server", false},
		{limbo, "", false},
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
	bucket          string
	issued, revoked int
	failRevoke      bool
	revocations     []issuedSnapshot
}

func (i *fakeRevokingIssuer) provider() string { return "test" }
func (i *fakeRevokingIssuer) storage() string  { return i.bucket }
func (i *fakeRevokingIssuer) Issue(context.Context, *api.MinecraftServer) (SnapshotCredentials, error) {
	i.issued++
	return SnapshotCredentials{fmt.Sprintf("%s-key-%d", i.bucket, i.issued), "scoped-secret"}, nil
}
func (i *fakeRevokingIssuer) Revoke(_ context.Context, _ *api.MinecraftServer, issued issuedSnapshot) error {
	i.revoked++
	if i.failRevoke {
		return errors.New("provider unavailable")
	}
	i.revocations = append(i.revocations, issued)
	return nil
}

func TestScopedCredentialReconcileAndDelete(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	key := client.ObjectKeyFromObject(cr)
	s, _ := testService(t, cr)
	issuer := &fakeRevokingIssuer{bucket: "bucket-a", failRevoke: true}
	s.UseCredentialIssuance(nil, issuer)
	t.Cleanup(s.credentials.queue.ShutDown)
	must(t, s.reconcileCredentials(t.Context(), key))
	must(t, s.reconcileCredentials(t.Context(), key))
	cr = kubeServer(t, s, key.Name)
	if issuer.issued != 1 || !slices.Contains(cr.Finalizers, iamCleanup) {
		t.Fatalf("issue count %d and finalizers %v", issuer.issued, cr.Finalizers)
	}
	if recordedSnapshot(cr) != (issuedSnapshot{Storage: "bucket-a", KeyID: "bucket-a-key-1"}) || cr.Annotations[issuerAnnotation] != "test" {
		t.Fatalf("issued identity was not recorded on the server: %v", cr.Annotations)
	}
	// The issuer now points at another bucket, but revocation targets what was issued.
	issuer.bucket = "bucket-b"
	must(t, s.kube.Delete(t.Context(), cr))
	if err := s.reconcileCredentials(t.Context(), key); err == nil {
		t.Fatal("provider failure stopped blocking deletion")
	}
	issuer.failRevoke = false
	must(t, s.reconcileCredentials(t.Context(), key))
	if err := s.kube.Get(t.Context(), key, cr); !kerrors.IsNotFound(err) || issuer.revoked != 2 {
		t.Fatalf("deletion result %v, provider revocations %d", err, issuer.revoked)
	}
	if !slices.Equal(issuer.revocations, []issuedSnapshot{{Storage: "bucket-a", KeyID: "bucket-a-key-1"}}) {
		t.Fatalf("revoked %v instead of the recorded identity", issuer.revocations)
	}
}

func TestSnapshotWriterFollowsStorageChange(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	key := client.ObjectKeyFromObject(cr)
	pod := &core.Pod{ObjectMeta: metav1.ObjectMeta{Name: cr.Name, Namespace: cr.Namespace, OwnerReferences: []metav1.OwnerReference{{
		APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: cr.Name, UID: cr.UID, Controller: new(true),
	}}}}
	s, _ := testService(t, cr, pod)
	issuer := &fakeRevokingIssuer{bucket: "bucket-a"}
	s.UseCredentialIssuance(nil, issuer)
	t.Cleanup(s.credentials.queue.ShutDown)
	must(t, s.reconcileCredentials(t.Context(), key))
	writer := func() string {
		t.Helper()
		var secret core.Secret
		must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-snapshot-world"}, &secret))
		return string(secret.Data[accessKey])
	}

	issuer.bucket = "bucket-b"
	must(t, s.reconcileCredentials(t.Context(), key))
	if writer() != "bucket-a-key-1" || issuer.revoked != 0 || recordedSnapshot(kubeServer(t, s, cr.Name)).Storage != "bucket-a" {
		t.Fatal("the writer of a running pod was rotated under it")
	}
	must(t, s.kube.Delete(t.Context(), pod))
	must(t, s.reconcileCredentials(t.Context(), key))
	must(t, s.reconcileCredentials(t.Context(), key))
	if !slices.Equal(issuer.revocations, []issuedSnapshot{{Storage: "bucket-a", KeyID: "bucket-a-key-1"}}) || issuer.issued != 2 {
		t.Fatalf("revocations %v after %d issues", issuer.revocations, issuer.issued)
	}
	if got := recordedSnapshot(kubeServer(t, s, cr.Name)); writer() != "bucket-b-key-2" || got != (issuedSnapshot{Storage: "bucket-b", KeyID: "bucket-b-key-2"}) {
		t.Fatalf("writer %q, record %v", writer(), got)
	}

	// A Secret holding a key the server does not record is not trusted as current.
	var secret core.Secret
	must(t, s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-snapshot-world"}, &secret))
	secret.Data[accessKey] = []byte("stale-key")
	must(t, s.kube.Update(t.Context(), &secret))
	must(t, s.reconcileCredentials(t.Context(), key))
	if got := recordedSnapshot(kubeServer(t, s, cr.Name)); writer() != "bucket-b-key-3" || got.KeyID != "bucket-b-key-3" {
		t.Fatalf("writer %q, record %v", writer(), got)
	}
}

func TestSnapshotRecordBackfillsLegacyCredentials(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	cr.Finalizers = []string{iamCleanup}
	cr.Annotations = map[string]string{issuerAnnotation: "test"}
	legacy := &core.Secret{
		ObjectMeta: metav1.ObjectMeta{Name: "nexus-snapshot-world", Namespace: cr.Namespace,
			Annotations: map[string]string{issuerAnnotation: "test"},
			OwnerReferences: []metav1.OwnerReference{{
				APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: cr.Name, UID: cr.UID,
			}}},
		Data: map[string][]byte{accessKey: []byte("legacy-key"), secretKey: []byte("legacy-secret")},
	}
	s, _ := testService(t, cr, legacy)
	issuer := &fakeRevokingIssuer{bucket: "bucket-a"}
	s.UseCredentialIssuance(nil, issuer)
	t.Cleanup(s.credentials.queue.ShutDown)
	must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(cr)))
	if got := recordedSnapshot(kubeServer(t, s, cr.Name)); issuer.issued != 0 || got != (issuedSnapshot{Storage: "bucket-a", KeyID: "legacy-key"}) {
		t.Fatalf("legacy writer reissued %d times, record %v", issuer.issued, got)
	}
}

// tokenFixture reconciles one server's token against a controlled clock.
type tokenFixture struct {
	t      *testing.T
	s      *Service
	public ed25519.PublicKey
	now    time.Time
	cr     *api.MinecraftServer
}

func newTokenFixture(t *testing.T, cr *api.MinecraftServer, records ...client.Object) *tokenFixture {
	t.Helper()
	s, _ := testService(t, append(records, cr)...)
	public, private, err := ed25519.GenerateKey(nil)
	must(t, err)
	s.UseCredentialIssuance(private, nil)
	t.Cleanup(s.credentials.queue.ShutDown)
	f := &tokenFixture{t: t, s: s, public: public, now: time.Unix(1_800_000_000, 0), cr: cr}
	s.now = func() time.Time { return f.now }
	return f
}

// reconcile returns the stored token and its claims.
func (f *tokenFixture) reconcile() (string, platform.Claims) {
	f.t.Helper()
	must(f.t, f.s.reconcileCredentials(f.t.Context(), client.ObjectKeyFromObject(f.cr)))
	var secret core.Secret
	must(f.t, f.s.kube.Get(f.t.Context(), client.ObjectKey{Namespace: f.cr.Namespace, Name: "nexus-token-" + f.cr.Name}, &secret))
	token := string(secret.Data[lobbyToken])
	claims, err := platform.VerifyToken(f.public, token, f.now)
	must(f.t, err)
	return token, claims
}

// accepted reports whether the API would still honor the token.
func (f *tokenFixture) accepted(token string) bool {
	claims, err := platform.VerifyToken(f.public, token, f.now)
	return err == nil && f.s.isCurrentServerCredential(f.t.Context(), claims)
}

func (f *tokenFixture) generation() string {
	return kubeServer(f.t, f.s, f.cr.Name).Annotations[tokenGeneration]
}

func (f *tokenFixture) setPhase(phase api.ServerPhase) {
	f.t.Helper()
	cr := kubeServer(f.t, f.s, f.cr.Name)
	cr.Status.Phase = phase
	must(f.t, f.s.kube.Status().Update(f.t.Context(), cr))
}

func TestWorkloadTokenExpiresAndRenews(t *testing.T) {
	t.Parallel()
	f := newTokenFixture(t, credentialServer("lobby-1", api.KindLobby, api.PersistenceEphemeral))
	first, claims := f.reconcile()
	if claims.Generation != 1 || claims.IssuedAt != f.now.Unix() || claims.ExpiresAt != f.now.Add(DefaultWorkloadTokenTTL).Unix() || f.generation() != "1" {
		t.Fatalf("first token claims %+v, server generation %q", claims, f.generation())
	}
	f.now = f.now.Add(11 * time.Hour)
	if kept, _ := f.reconcile(); kept != first {
		t.Fatal("token was reissued before half of its lifetime elapsed")
	}
	f.now = f.now.Add(2 * time.Hour)
	renewed, claims := f.reconcile()
	if renewed == first || claims.Generation != 1 || claims.ExpiresAt != f.now.Add(DefaultWorkloadTokenTTL).Unix() || f.generation() != "1" {
		t.Fatalf("renewal claims %+v, server generation %q", claims, f.generation())
	}
	// Renewal keeps the generation, so a pod still holding the first token works until it expires.
	if !f.accepted(first) || !f.accepted(renewed) {
		t.Fatal("renewal invalidated an unexpired token")
	}
	f.now = f.now.Add(11*time.Hour + time.Second)
	if f.accepted(first) || !f.accepted(renewed) {
		t.Fatal("the first token outlived its expiry")
	}
	// A token for the current generation still needs an expiry.
	unbounded, err := platform.SignToken(f.s.credentials.key, platform.Claims{
		Subject: "server:lobby-1", Role: "lobby", ServerUID: string(f.cr.UID), Generation: 1,
	})
	must(t, err)
	if f.accepted(unbounded) {
		t.Fatal("accepted a current-generation token without an expiry")
	}
	if err := f.s.UseWorkloadTokenTTL(time.Minute); err == nil {
		t.Fatal("accepted a lifetime shorter than Secret propagation")
	}
	must(t, f.s.UseWorkloadTokenTTL(time.Hour))
	if _, claims := f.reconcile(); claims.ExpiresAt != f.now.Add(time.Hour).Unix() {
		t.Fatalf("configured lifetime was not applied: %+v", claims)
	}
}

func TestWorkloadTokenRevocationGeneration(t *testing.T) {
	t.Parallel()
	f := newTokenFixture(t, credentialServer("world", api.KindPersistent, api.PersistenceSnapshot))
	f.setPhase(api.PhaseReady)
	first, _ := f.reconcile()
	secretKey := client.ObjectKey{Namespace: f.cr.Namespace, Name: "nexus-token-world"}

	// Replacing the Secret revokes everything issued before it, without a grace period.
	must(t, f.s.kube.Delete(t.Context(), &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: secretKey.Name, Namespace: secretKey.Namespace}}))
	second, claims := f.reconcile()
	if claims.Generation != 2 || f.generation() != "2" || f.accepted(first) || !f.accepted(second) {
		t.Fatalf("Secret replacement left generation %q, claims %+v", f.generation(), claims)
	}
	// So does content this issuer would not have stored.
	var secret core.Secret
	must(t, f.s.kube.Get(t.Context(), secretKey, &secret))
	secret.Data[lobbyToken] = []byte(first)
	must(t, f.s.kube.Update(t.Context(), &secret))
	third, claims := f.reconcile()
	if claims.Generation != 3 || f.accepted(first) || f.accepted(second) || !f.accepted(third) {
		t.Fatalf("stale Secret content was kept: %+v", claims)
	}

	// Hibernation removes the pod: its token stops working at once and is retired for good.
	f.setPhase(api.PhaseHibernated)
	if f.accepted(third) {
		t.Fatal("token accepted for a world without a pod")
	}
	fourth, claims := f.reconcile()
	if again, _ := f.reconcile(); claims.Generation != 4 || again != fourth || f.generation() != "4" {
		t.Fatalf("hibernation must retire the mounted token exactly once: %+v, generation %q", claims, f.generation())
	}
	f.setPhase(api.PhaseStarting)
	if !f.accepted(fourth) || !f.accepted(third) {
		t.Fatal("a pod that raced the rotation needs the short grace period")
	}
	f.now = f.now.Add(tokenRotationGrace)
	if !f.accepted(fourth) || f.accepted(third) {
		t.Fatal("the retired generation outlived its grace period")
	}
	if kept, _ := f.reconcile(); kept != fourth || f.generation() != "4" {
		t.Fatal("waking the world rotated its fresh token")
	}
	// The next hibernation retires the token this run mounted.
	f.setPhase(api.PhaseHibernated)
	if _, claims := f.reconcile(); claims.Generation != 5 {
		t.Fatalf("second hibernation kept generation %d", claims.Generation)
	}

	f.setPhase(api.PhaseTerminated)
	if current, _ := f.reconcile(); f.accepted(current) {
		t.Fatal("token accepted for a terminated server")
	}
	f.setPhase(api.PhaseReady)
	must(t, f.s.kube.Delete(t.Context(), kubeServer(t, f.s, "world")))
	if current, _ := f.reconcile(); f.accepted(current) {
		t.Fatal("token accepted for a deleted server")
	}
}

func TestWorkloadTokenAdoptsEarlierIssuance(t *testing.T) {
	t.Parallel()
	cr := credentialServer("lobby-1", api.KindLobby, api.PersistenceEphemeral)
	f := newTokenFixture(t, cr)
	sign := func(claims platform.Claims) string {
		t.Helper()
		claims.Subject, claims.Role, claims.ServerUID = "server:lobby-1", "lobby", string(cr.UID)
		token, err := platform.SignToken(f.s.credentials.key, claims)
		must(t, err)
		return token
	}
	store := func(token string, annotations map[string]string) {
		t.Helper()
		secret := &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: "nexus-token-lobby-1", Namespace: cr.Namespace, Annotations: annotations,
			OwnerReferences: []metav1.OwnerReference{{APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: cr.Name, UID: cr.UID}}},
			Data: map[string][]byte{lobbyToken: []byte(token)}}
		_ = f.s.kube.Delete(t.Context(), secret.DeepCopy())
		must(t, f.s.kube.Create(t.Context(), secret))
	}

	// A token from before expiry and generations is held by a pod that cannot reload it.
	legacy := sign(platform.Claims{IssuedAt: f.now.Unix()})
	store(legacy, nil)
	if !f.accepted(legacy) {
		t.Fatal("a pre-upgrade token must work until issuance adopts the server")
	}
	issued, claims := f.reconcile()
	if claims.Generation != 1 || claims.ExpiresAt == 0 || !f.accepted(issued) || !f.accepted(legacy) {
		t.Fatalf("adoption claims %+v", claims)
	}
	f.now = f.now.Add(DefaultWorkloadTokenTTL)
	if f.accepted(legacy) {
		t.Fatal("a pre-upgrade token must expire one lifetime after adoption")
	}

	// A stored token whose generation was never promoted is promoted, not replaced.
	pending := sign(platform.Claims{Generation: 2, IssuedAt: f.now.Unix(), ExpiresAt: f.now.Add(time.Hour).Unix()})
	until := f.now.Add(time.Minute).UTC().Format(time.RFC3339)
	store(pending, map[string]string{tokenGeneration: "2", tokenPreviousUntil: until})
	if f.accepted(pending) {
		t.Fatal("accepted a generation the server has not named")
	}
	kept, _ := f.reconcile()
	server := kubeServer(t, f.s, cr.Name)
	if kept != pending || server.Annotations[tokenGeneration] != "2" || server.Annotations[tokenPreviousUntil] != until || !f.accepted(pending) {
		t.Fatalf("pending generation was not promoted: %v", server.Annotations)
	}
}

func TestGameWorkloadTokensIndependentOfModeration(t *testing.T) {
	t.Parallel()
	for _, test := range []struct {
		kind     api.ServerKind
		enabled  bool
		wantRole string
	}{
		{api.KindMinigame, true, "server"},
		{api.KindCustomGame, true, "server"},
		{api.KindLobby, true, "lobby"},
		{api.KindLimbo, true, ""},
		{api.KindMinigame, false, "server"},
		{api.KindCustomGame, false, "server"},
	} {
		cr := credentialServer("game", test.kind, api.PersistenceEphemeral)
		s, _ := testService(t, cr)
		s.config.OfficialModeration = test.enabled
		public, private, err := ed25519.GenerateKey(nil)
		must(t, err)
		s.UseCredentialIssuance(private, nil)
		t.Cleanup(s.credentials.queue.ShutDown)
		s.ServerEvents(t.Context()).OnAdd(cr, false)
		if queued := s.credentials.queue.Len() == 1; queued != (test.wantRole != "") {
			t.Fatalf("%s with moderation=%v queued=%v", test.kind, test.enabled, queued)
		}
		must(t, s.reconcileCredentials(t.Context(), client.ObjectKeyFromObject(cr)))
		var secret core.Secret
		err = s.kube.Get(t.Context(), client.ObjectKey{Namespace: cr.Namespace, Name: "nexus-token-game"}, &secret)
		if test.wantRole == "" {
			if !kerrors.IsNotFound(err) {
				t.Fatalf("%s with moderation=%v received a token: %v", test.kind, test.enabled, err)
			}
			continue
		}
		must(t, err)
		claims, err := platform.VerifyToken(public, string(secret.Data[lobbyToken]), s.now())
		must(t, err)
		if claims.Role != test.wantRole || claims.Subject != "server:game" || claims.ServerUID != string(cr.UID) ||
			!s.isCurrentServerCredential(t.Context(), claims) {
			t.Fatalf("%s token claims %+v", test.kind, claims)
		}
		// Turning moderation off leaves the match reporting credential current.
		s.config.OfficialModeration = false
		if !s.isCurrentServerCredential(t.Context(), claims) {
			t.Fatalf("%s lost its credential when moderation was disabled", test.kind)
		}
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
