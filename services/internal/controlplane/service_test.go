package controlplane

import (
	"context"
	"crypto/ed25519"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	pbconnect "github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"google.golang.org/protobuf/proto"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/client/interceptor"
)

const (
	ownerID  = "fe117020-87cc-4772-92b7-497ded690ad3"
	friendID = "c39d5b64-13d5-4a81-a310-f49ac1fe68f9"
	otherID  = "c66985c9-ae2c-4ad2-a4b1-577b793cf455"
)

type fakeBus struct {
	mu        sync.Mutex
	events    []eventRecord
	live      []LiveServer
	fail      bool
	locations map[string]string
}

func (b *fakeBus) Publish(_ context.Context, subject string, payload []byte) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.fail {
		return errors.New("injected NATS outage")
	}
	b.events = append(b.events, eventRecord{Subject: subject, Payload: slices.Clone(payload)})
	return nil
}

func (b *fakeBus) Servers() []LiveServer {
	b.mu.Lock()
	defer b.mu.Unlock()
	return slices.Clone(b.live)
}

func (*fakeBus) Ready() bool { return true }

func (b *fakeBus) PlayerServer(id string) string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.locations[id]
}

func testService(t *testing.T, records ...client.Object) (*Service, *fakeBus) {
	t.Helper()
	return testServiceWith(t, NewMemoryStore(), records...)
}

func testServiceWith(t *testing.T, store Store, records ...client.Object) (*Service, *fakeBus) {
	t.Helper()
	scheme := runtime.NewScheme()
	must(t, api.AddToScheme(scheme))
	must(t, core.AddToScheme(scheme))
	kube := fake.NewClientBuilder().WithScheme(scheme).WithStatusSubresource(&api.MinecraftServer{}).
		WithInterceptorFuncs(specGenerations()).WithObjects(append(records, survivalTemplate())...).Build()
	bus := &fakeBus{}
	s, err := NewService(DefaultConfig(), store, kube, bus, quietLogger())
	must(t, err)
	return s, bus
}

// specGenerations makes the fake API server advance metadata.generation when a
// MinecraftServer spec changes, as the real one does. Retirement confirmations
// are only trusted for the generation they observed.
func specGenerations() interceptor.Funcs {
	bump := func(ctx context.Context, kube client.WithWatch, obj client.Object) {
		cr, ok := obj.(*api.MinecraftServer)
		if !ok {
			return
		}
		var stored api.MinecraftServer
		if kube.Get(ctx, client.ObjectKeyFromObject(cr), &stored) == nil && !equality.Semantic.DeepEqual(stored.Spec, cr.Spec) {
			cr.Generation = stored.Generation + 1
		}
	}
	return interceptor.Funcs{
		Update: func(ctx context.Context, kube client.WithWatch, obj client.Object, opts ...client.UpdateOption) error {
			bump(ctx, kube, obj)
			return kube.Update(ctx, obj, opts...)
		},
		Patch: func(ctx context.Context, kube client.WithWatch, obj client.Object, patch client.Patch, opts ...client.PatchOption) error {
			bump(ctx, kube, obj)
			return kube.Patch(ctx, obj, patch, opts...)
		},
	}
}

func quietLogger() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func survivalTemplate() *api.ServerTemplate {
	return &api.ServerTemplate{
		ObjectMeta: metav1.ObjectMeta{Name: "survival", Namespace: "nexus"},
		Spec: api.ServerTemplateSpec{
			DisplayName: "Survival", Kind: api.KindPersistent, GameType: "survival",
			PlayerCreatable: true, Image: "nexus:dev", MaxPlayers: 8, MemoryMB: 1536,
			Lifecycle: api.LifecycleSpec{WakeOnPing: true, IdleTimeoutSeconds: 120},
			Options: []api.TemplateOption{
				{Key: "hardcore", Type: "bool", DefaultValue: "false"},
				{Key: "size", Type: "int", Min: 1, Max: 20},
				{Key: "difficulty", Type: "enum", Choices: []string{"easy", "hard"}},
			},
			DefaultSettings: map[string]string{"difficulty": "easy", "managed": "yes"},
		},
	}
}

func asRole(ctx context.Context, role, subject string) context.Context {
	return context.WithValue(ctx, identityKey{}, platform.Claims{Role: role, Subject: subject})
}

func lobby(t *testing.T) context.Context { return asRole(t.Context(), "lobby", "server:lobby") }

func admin(t *testing.T) context.Context { return asRole(t.Context(), "admin", "admin:test") }

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func code(t *testing.T, err error, want connect.Code) {
	t.Helper()
	if connect.CodeOf(err) != want {
		t.Fatalf("code = %v, want %v (error %v)", connect.CodeOf(err), want, err)
	}
}

func create(t *testing.T, s *Service, owner, display string, visibility v1.Visibility) *v1.Server {
	t.Helper()
	reply, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		TemplateId: "survival", ActorUuid: owner, DisplayName: display, Visibility: visibility,
		Settings: map[string]string{"difficulty": "hard", "size": "8"},
	}))
	must(t, err)
	return reply.Msg.Server
}

func kubeServer(t *testing.T, s *Service, id string) *api.MinecraftServer {
	t.Helper()
	cr := new(api.MinecraftServer)
	must(t, s.kube.Get(t.Context(), types.NamespacedName{Name: id, Namespace: "nexus"}, cr))
	return cr
}

func phase(t *testing.T, s *Service, id string, status api.MinecraftServerStatus) *api.MinecraftServer {
	t.Helper()
	cr := kubeServer(t, s, id)
	status.ObservedGeneration = cr.Generation
	if status.Phase == api.PhaseHibernated || status.Phase == api.PhaseTerminated {
		// The operator confirms retirement once no pod remains for this generation.
		status.Conditions = append(status.Conditions, metav1.Condition{
			Type: conditionRetirementConfirmed, Status: metav1.ConditionTrue, Reason: string(status.Phase),
			ObservedGeneration: cr.Generation, LastTransitionTime: metav1.Now(),
		})
	}
	cr.Status = status
	must(t, s.kube.Status().Update(t.Context(), cr))
	must(t, s.observeServer(t.Context(), cr))
	return cr
}

func TestServerManagement(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	server := create(t, s, ownerID, "My Survival #2", v1.Visibility_VISIBILITY_PRIVATE)
	if !regexp.MustCompile(`^srv-[0-9a-hjkmnp-tv-z]{26}$`).MatchString(server.Id) ||
		server.Slug != "my-survival-2" || len(server.Hostnames) != 1 ||
		server.Hostnames[0] != "my-survival-2.play.example.test" || server.Phase != pending {
		t.Fatalf("unexpected server %v", server)
	}
	cr := kubeServer(t, s, server.Id)
	if cr.Spec.Lifecycle.DesiredState != api.DesiredRunning || !cr.Spec.Lifecycle.WakeOnPing ||
		cr.Spec.Persistence.Mode != api.PersistenceSnapshot || cr.Spec.Persistence.SnapshotPrefix != "servers/"+server.Id+"/" ||
		cr.Spec.Placement.PriorityClassName != "nexus-free" || cr.Spec.Settings["hardcore"] != "false" ||
		cr.Spec.Settings["managed"] != "yes" || cr.Spec.Settings["difficulty"] != "hard" {
		t.Fatalf("unexpected spec %+v", cr.Spec)
	}
	_, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		TemplateId: "survival", ActorUuid: ownerID, DisplayName: "Another world",
	}))
	code(t, err, connect.CodeResourceExhausted)
	_, err = s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{Id: server.Id, ActorUuid: otherID}))
	code(t, err, connect.CodePermissionDenied)

	freshName := "Hillside"
	update, err := s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
		Id: server.Id, ActorUuid: ownerID, DisplayName: &freshName, AddMemberUuids: []string{friendID},
		Settings: map[string]string{"size": "", "difficulty": ""},
	}))
	must(t, err)
	if update.Msg.Server.DisplayName != freshName || !slices.Equal(update.Msg.Server.MemberUuids, []string{friendID}) {
		t.Fatalf("update returned %v", update.Msg.Server)
	}
	cr = kubeServer(t, s, server.Id)
	if _, found := cr.Spec.Settings["size"]; found || cr.Spec.Settings["difficulty"] != "easy" ||
		cr.Spec.DisplayName != freshName {
		t.Fatalf("unexpected updated spec %v", cr.Spec)
	}
	_, err = s.StopServer(lobby(t), connect.NewRequest(&v1.StopServerRequest{Id: server.Id, ActorUuid: friendID}))
	code(t, err, connect.CodePermissionDenied)
	_, err = s.StopServer(lobby(t), connect.NewRequest(&v1.StopServerRequest{Id: server.Id, ActorUuid: ownerID}))
	must(t, err)
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredHibernated {
		t.Fatalf("desired state = %s", desired)
	}
	phase(t, s, server.Id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
	_, err = s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: server.Id, ActorUuid: friendID}))
	must(t, err)
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredRunning {
		t.Fatalf("desired state = %s", desired)
	}
	_, err = s.DeleteServer(admin(t), connect.NewRequest(&v1.DeleteServerRequest{Id: server.Id}))
	must(t, err)
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredTerminated {
		t.Fatalf("delete should first retire the runtime, got %s", desired)
	}
	_, err = s.GetServer(lobby(t), connect.NewRequest(&v1.GetServerRequest{Id: server.Id}))
	code(t, err, connect.CodeNotFound)
	phase(t, s, server.Id, api.MinecraftServerStatus{Phase: api.PhaseTerminated})
	must(t, s.applyPending(t.Context()))
	if err := s.kube.Get(t.Context(), client.ObjectKeyFromObject(cr), &api.MinecraftServer{}); !kerrors.IsNotFound(err) {
		t.Fatalf("expected object to be gone, got %v", err)
	}
	must(t, s.flushEvents(t.Context()))
	var changes []string
	var snapshot string
	for _, event := range bus.events {
		switch event.Subject {
		case snapshotSubject:
			snapshot = string(event.Payload)
		case lifecycleSubject:
			var decoded v1.ServerLifecycleEvent
			must(t, proto.Unmarshal(event.Payload, &decoded))
			changes = append(changes, decoded.Change)
		}
	}
	if !slices.Equal(changes, []string{"created", "updated", "phase_changed", "phase_changed", "deleted"}) ||
		!strings.Contains(snapshot, "servers/"+server.Id+"/") {
		t.Fatalf("changes %v, snapshot %q", changes, snapshot)
	}
	profile, err := s.GetProfile(lobby(t), connect.NewRequest(&v1.GetProfileRequest{Uuid: ownerID}))
	must(t, err)
	if profile.Msg.Profile.OwnedServers != 0 {
		t.Fatalf("server still counts against ownership quota: %v", profile.Msg.Profile)
	}
}

func TestConcurrentCreateQuotaAndSlug(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	url := "Same world"
	results := make(chan error, 2)
	for range 2 {
		go func() {
			_, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
				TemplateId: "survival", ActorUuid: ownerID, DisplayName: url,
			}))
			results <- err
		}()
	}
	var accepted, denied int
	for range 2 {
		err := <-results
		switch {
		case err == nil:
			accepted++
		case connect.CodeOf(err) == connect.CodeResourceExhausted:
			denied++
		default:
			t.Fatal(err)
		}
	}
	if accepted != 1 || denied != 1 {
		t.Fatalf("accepted %d, denied %d", accepted, denied)
	}
	_, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		ActorUuid: friendID, TemplateId: "survival", Slug: "same-world",
	}))
	code(t, err, connect.CodeAlreadyExists)
	_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		ActorUuid: friendID, TemplateId: "survival", Slug: "lobby",
	}))
	code(t, err, connect.CodeInvalidArgument)
	second := create(t, s, friendID, url, v1.Visibility_VISIBILITY_PUBLIC)
	if !strings.HasPrefix(second.Slug, "same-world-") {
		t.Fatalf("generated collision slug %q", second.Slug)
	}
}

func TestTemplateOptionValidation(t *testing.T) {
	t.Parallel()
	tests := []struct {
		typ, input string
		valid      bool
	}{
		{"bool", "true", true}, {"bool", "1", false},
		{"int", "10", true}, {"int", "21", false}, {"int", "3.5", false},
		{"enum", "a", true}, {"enum", "a,b", false},
		{"multi_enum", "", true}, {"multi_enum", "a,b", true}, {"multi_enum", "a,a", false},
		{"multi_enum", "a,wat", false}, {"string", "hello there", true},
		{"string", "A\x00B", false}, {"text", "invented", false},
	}
	for _, test := range tests {
		t.Run(test.typ+"/"+test.input, func(t *testing.T) {
			option := api.TemplateOption{Key: "field", Type: test.typ, Min: 1, Max: 20, Choices: []string{"a", "b"}}
			if err := validateOption(option, test.input); (err == nil) != test.valid {
				t.Fatalf("validate %q as %s: %v", test.input, test.typ, err)
			}
		})
	}
}

func TestTemplateAndCatalogFilters(t *testing.T) {
	t.Parallel()
	premium := survivalTemplate()
	premium.Name, premium.Spec.RequiredPlan, premium.Spec.MemoryMB = "premium", "pro", 4096
	restricted := survivalTemplate()
	restricted.Name, restricted.Spec.PlayerCreatable = "staff", false
	s, _ := testService(t, premium, restricted)
	available, err := s.ListTemplates(lobby(t), connect.NewRequest(&v1.ListTemplatesRequest{ViewerUuid: ownerID}))
	must(t, err)
	if len(available.Msg.Templates) != 1 || available.Msg.Templates[0].Id != "survival" {
		t.Fatalf("unexpected free templates %v", available.Msg.Templates)
	}
	_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{ActorUuid: ownerID, TemplateId: "premium"}))
	code(t, err, connect.CodePermissionDenied)
	_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{ActorUuid: ownerID, TemplateId: "staff"}))
	code(t, err, connect.CodePermissionDenied)
	_, err = s.CreateServer(admin(t), connect.NewRequest(&v1.CreateServerRequest{TemplateId: "staff", DisplayName: "Amber"}))
	must(t, err)
	hidden := create(t, s, ownerID, "Beryl", v1.Visibility_VISIBILITY_PRIVATE)
	public := create(t, s, friendID, "Coral", v1.Visibility_VISIBILITY_PUBLIC)
	list, err := s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{ViewerUuid: otherID}))
	must(t, err)
	if len(list.Msg.Servers) != 1 || list.Msg.Servers[0].Id != public.Id {
		t.Fatalf("unexpected visible list: %v", list.Msg.Servers)
	}
	first, err := s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{
		OrderBy: "name_asc", Page: &v1.PageRequest{PageSize: 1},
	}))
	must(t, err)
	second, err := s.ListServers(lobby(t), connect.NewRequest(&v1.ListServersRequest{
		OrderBy: "name_asc", Page: &v1.PageRequest{PageSize: 1, PageToken: first.Msg.NextPageToken},
	}))
	must(t, err)
	if first.Msg.Servers[0].DisplayName != "Amber" || second.Msg.Servers[0].Id != hidden.Id {
		t.Fatalf("unexpected pages: %v and %v", first.Msg, second.Msg)
	}
}

type failingCreate struct {
	client.Client
}

func (f failingCreate) Create(context.Context, client.Object, ...client.CreateOption) error {
	return errors.New("injected Kubernetes outage")
}

func TestCreateReconcilesAfterRestart(t *testing.T) {
	t.Parallel()
	s, bus := testService(t)
	kube := s.kube
	s.kube = failingCreate{Client: kube}
	server := create(t, s, ownerID, "Durable", v1.Visibility_VISIBILITY_PUBLIC)
	again, err := NewService(DefaultConfig(), s.store, kube, bus, quietLogger())
	must(t, err)
	must(t, again.applyPending(t.Context()))
	if created := kubeServer(t, again, server.Id); created.Spec.DisplayName != "Durable" {
		t.Fatalf("could not recover queued operation: %v", created)
	}
	bus.fail = true
	if err := s.flushEvents(t.Context()); err == nil {
		t.Fatal("expected publish failure")
	}
	bus.fail = false
	must(t, again.flushEvents(t.Context()))
	must(t, again.flushEvents(t.Context()))
	if len(bus.events) != 1 {
		t.Fatalf("got %d events after retry", len(bus.events))
	}
}

func TestEd25519AuthAcrossProtocols(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	existing := create(t, s, ownerID, "Public", v1.Visibility_VISIBILITY_PUBLIC)
	publicKey, privateKey, err := ed25519.GenerateKey(nil)
	must(t, err)
	httpServer := httptest.NewUnstartedServer(s.Handler(publicKey, func() bool { return true }))
	httpServer.Config.Protocols = new(http.Protocols)
	httpServer.Config.Protocols.SetHTTP1(true)
	httpServer.Config.Protocols.SetUnencryptedHTTP2(true)
	httpServer.Start()
	t.Cleanup(httpServer.Close)
	t.Run("missing token", func(t *testing.T) {
		rpc := pbconnect.NewServerServiceClient(httpServer.Client(), httpServer.URL)
		_, err := rpc.GetServer(t.Context(), connect.NewRequest(&v1.GetServerRequest{Id: existing.Id}))
		code(t, err, connect.CodeUnauthenticated)
	})
	t.Run("scoped server role", func(t *testing.T) {
		rpc := pbconnect.NewServerServiceClient(httpServer.Client(), httpServer.URL, connect.WithProtoJSON())
		token, err := platform.SignToken(privateKey, platform.Claims{Subject: "server:" + existing.Id, Role: "server"})
		must(t, err)
		get := connect.NewRequest(&v1.GetServerRequest{Id: existing.Id})
		get.Header().Set("Authorization", "Bearer "+token)
		response, err := rpc.GetServer(t.Context(), get)
		must(t, err)
		if response.Msg.Server.Id != existing.Id {
			t.Fatalf("wrong Connect JSON response %v", response.Msg)
		}
		create := connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", ActorUuid: friendID})
		create.Header().Set("Authorization", "Bearer "+token)
		_, err = rpc.CreateServer(t.Context(), create)
		code(t, err, connect.CodePermissionDenied)
	})
	t.Run("gRPC over cleartext HTTP2", func(t *testing.T) {
		transport := &http.Transport{Protocols: new(http.Protocols)}
		transport.Protocols.SetUnencryptedHTTP2(true)
		t.Cleanup(transport.CloseIdleConnections)
		rpc := pbconnect.NewServerServiceClient(&http.Client{Transport: transport}, httpServer.URL, connect.WithGRPC())
		token, err := platform.SignToken(privateKey, platform.Claims{Subject: "proxy:edge", Role: "proxy", ExpiresAt: time.Now().Add(time.Minute).Unix()})
		must(t, err)
		req := connect.NewRequest(&v1.ResolveHostRequest{Hostname: existing.Hostnames[0], IsLogin: true, PlayerUuid: otherID})
		req.Header().Set("Authorization", "Bearer "+token)
		response, err := rpc.ResolveHost(t.Context(), req)
		must(t, err)
		if response.Msg.Server.GetId() != existing.Id {
			t.Fatalf("unexpected gRPC response %v", response.Msg)
		}
	})
}

func TestDeleteAfterWakeKeepsSlotDuringInformerLag(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		world := create(t, s, ownerID, "Waking", v1.Visibility_VISIBILITY_PRIVATE)
		stopAndHibernate(t, s, world.Id)
		_, err := s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: world.Id, ActorUuid: ownerID}))
		must(t, err)
		// Kubernetes accepted the wake. The informer still projects the preceding hibernation.
		_, err = s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{Id: world.Id, ActorUuid: ownerID}))
		must(t, err)
		_, err = s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{TemplateId: "survival", ActorUuid: ownerID}))
		code(t, err, connect.CodeResourceExhausted)
	})
}
