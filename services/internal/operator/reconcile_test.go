package operator

import (
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/reconcile"
)

func fakeAPI(t *testing.T, objects ...client.Object) client.Client {
	t.Helper()
	scheme := runtime.NewScheme()
	for _, add := range []func(*runtime.Scheme) error{core.AddToScheme, rbac.AddToScheme, api.AddToScheme} {
		if err := add(scheme); err != nil {
			t.Fatal(err)
		}
	}
	return fake.NewClientBuilder().WithScheme(scheme).WithStatusSubresource(&api.MinecraftServer{}, &api.ServerFleet{}, &core.Pod{}).WithObjects(objects...).Build()
}
func writerSecret(s *api.MinecraftServer) *core.Secret {
	return &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: "nexus-snapshot-" + s.Name, Namespace: s.Namespace}, Data: map[string][]byte{"AWS_ACCESS_KEY_ID": []byte("test"), "AWS_SECRET_ACCESS_KEY": []byte("test")}}
}
func step(t *testing.T, r reconcile.Reconciler, key client.ObjectKey) ctrl.Result {
	t.Helper()
	res, err := r.Reconcile(t.Context(), ctrl.Request{NamespacedName: key})
	if err != nil {
		t.Fatal(err)
	}
	return res
}
func fetch(t *testing.T, c client.Client, key client.ObjectKey, obj client.Object) {
	t.Helper()
	if err := c.Get(t.Context(), key, obj); err != nil {
		t.Fatal(err)
	}
}
func editServer(t *testing.T, c client.Client, key client.ObjectKey, fn func(*api.MinecraftServer)) {
	t.Helper()
	s := &api.MinecraftServer{}
	fetch(t, c, key, s)
	if s.Annotations == nil {
		s.Annotations = map[string]string{}
	}
	fn(s)
	if err := c.Update(t.Context(), s); err != nil {
		t.Fatal(err)
	}
}
func assertPhase(t *testing.T, c client.Client, key client.ObjectKey, want api.ServerPhase) *api.MinecraftServer {
	t.Helper()
	s := &api.MinecraftServer{}
	fetch(t, c, key, s)
	if s.Status.Phase != want {
		t.Fatalf("phase=%s want %s (%s)", s.Status.Phase, want, s.Status.Message)
	}
	return s
}
func TestHibernateWake(t *testing.T) {
	now := time.Unix(10000, 0)
	s, tpl := objects()
	s.Spec.Kind = api.KindPersistent
	s.Spec.Persistence.Mode = api.PersistenceSnapshot
	s.Spec.Lifecycle.IdleTimeoutSeconds = 60
	c := fakeAPI(t, s, tpl, writerSecret(s))
	key := client.ObjectKeyFromObject(s)
	r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	step(t, r, key)
	var role rbac.Role
	fetch(t, c, client.ObjectKey{Namespace: s.Namespace, Name: agentName(s.Name)}, &role)
	if len(role.Rules) != 1 || len(role.Rules[0].ResourceNames) != 1 || role.Rules[0].ResourceNames[0] != s.Name || fmt.Sprint(role.Rules[0].Verbs) != "[get watch patch]" {
		t.Fatal(role.Rules)
	}
	pod := &core.Pod{}
	fetch(t, c, key, pod)
	pod.UID = "pod-1"
	if err := c.Update(t.Context(), pod); err != nil {
		t.Fatal(err)
	}
	pod.Status = core.PodStatus{PodIP: "10.1.1.2", Phase: core.PodRunning, Conditions: []core.PodCondition{{Type: core.PodReady, Status: core.ConditionTrue}}}
	if err := c.Status().Update(t.Context(), pod); err != nil {
		t.Fatal(err)
	}
	editServer(t, c, key, func(s *api.MinecraftServer) {
		s.Annotations[api.AnnotationPlayers] = "0"
		s.Annotations[api.AnnotationLastSnapshot] = `{"key":"old"}`
		s.Annotations[api.AnnotationLastActivity] = now.Format(time.RFC3339)
	})
	res := step(t, r, key)
	ready := assertPhase(t, c, key, api.PhaseReady)
	if res.RequeueAfter != time.Minute || ready.Status.PodIP != pod.Status.PodIP || ready.Status.ReadyTime == nil || ready.Status.LastSnapshot.Key != "old" {
		t.Fatal("ready status", ready.Status, res)
	}
	now = now.Add(time.Minute)
	step(t, r, key)
	step(t, r, key)
	step(t, r, key)
	draining := assertPhase(t, c, key, api.PhaseDraining)
	if draining.Spec.Lifecycle.DesiredState != api.DesiredHibernated || draining.Annotations[api.AnnotationDrainRequested] != "true" {
		t.Fatal("idle stop was not persisted")
	}
	// Simulate a periodic upload during the drain window and a leadership change.
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationLastSnapshot] = `{"key":"periodic"}` })
	r = &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	now = now.Add(drainInterval)
	editServer(t, c, key, func(s *api.MinecraftServer) {
		s.Annotations[api.AnnotationDrainAck] = draining.Annotations[api.AnnotationRetirementID]
	})
	step(t, r, key) // start the final save
	current := &api.MinecraftServer{}
	fetch(t, c, key, current)
	id := current.Annotations[api.AnnotationRetirementID]
	if id == "" || current.Annotations[api.AnnotationSaveRequest] != id {
		t.Fatal(current.Annotations)
	}
	// No annotation is delivered. The operator must independently prove the commit.
	for _, tc := range []struct {
		name string
		ref  api.SnapshotRef
		err  error
	}{
		{"storage unavailable", api.SnapshotRef{}, errors.New("unavailable")},
		{"periodic after last read", api.SnapshotRef{Key: "periodic", Kind: "periodic", RetirementID: id, PodUID: "pod-1"}, nil},
		{"stale retirement", api.SnapshotRef{Key: "previous", Kind: "final", RetirementID: "old", PodUID: "pod-1"}, nil},
		{"wrong pod", api.SnapshotRef{Key: "wrong", Kind: "final", RetirementID: id, PodUID: "pod-2"}, nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r.Manifest = func(context.Context, string, string) (api.SnapshotRef, error) { return tc.ref, tc.err }
			if step(t, r, key).RequeueAfter <= 0 {
				t.Fatal("did not retry")
			}
			assertPhase(t, c, key, api.PhaseHibernating)
			fetch(t, c, key, &core.Pod{})
		})
	}
	r.Manifest = func(_ context.Context, bucket, prefix string) (api.SnapshotRef, error) {
		if bucket != "nexus" || prefix != "servers/test-01" {
			t.Fatalf("wrong manifest: %s %s", bucket, prefix)
		}
		return api.SnapshotRef{Key: "final", Kind: "final", RetirementID: id, PodUID: "pod-1"}, nil
	}
	step(t, r, key)
	step(t, r, key)
	step(t, r, key)
	sleeping := assertPhase(t, c, key, api.PhaseHibernated)
	if sleeping.Status.PodIP != "" || sleeping.Status.LastSnapshot.Key != "final" {
		t.Fatal(sleeping.Status)
	}
	now = now.Add(time.Hour)
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = api.DesiredRunning })
	step(t, r, key)
	step(t, r, key)
	wake := assertPhase(t, c, key, api.PhasePending)
	fetch(t, c, key, pod)
	required := false
	for _, e := range pod.Spec.Containers[0].Env {
		if e.Name == "NEXUS_REQUIRE_SNAPSHOT" && e.Value == "true" {
			required = true
		}
	}
	if !required {
		t.Fatal("wake could initialize a blank world")
	}
	if wake.Status.ReadyTime != nil || wake.Annotations[api.AnnotationDrainRequested] != "" || wake.Status.LastSnapshot.Key != "final" {
		t.Fatal(wake.Status)
	}
}
func TestDriftAndTemplateIsolation(t *testing.T) {
	s, tpl := objects()
	s.Spec.Kind = api.KindPersistent
	s.Spec.Persistence.Mode = api.PersistenceSnapshot
	c := fakeAPI(t, s, tpl, writerSecret(s))
	r := &ServerReconciler{Client: c, PodConfig: testConfig}
	key := client.ObjectKeyFromObject(s)
	step(t, r, key)
	tpl.Spec.Image = "other:2"
	if err := c.Update(t.Context(), tpl); err != nil {
		t.Fatal(err)
	}
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationPlayers] = "0" })
	step(t, r, key)
	current := &api.MinecraftServer{}
	fetch(t, c, key, current)
	if current.Annotations[retirementKey] != "" {
		t.Fatal("template edit disrupted running server")
	}
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.MemoryMB = 777; s.Annotations[api.AnnotationPlayers] = "2" })
	step(t, r, key)
	fetch(t, c, key, current)
	if current.Annotations[retirementKey] != "" {
		t.Fatal("drift disrupted occupied snapshot")
	}
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationPlayers] = "0" })
	step(t, r, key)
	fetch(t, c, key, current)
	if current.Annotations[retirementKey] == "" {
		t.Fatal("drift not detected")
	}
}
func TestCrashRetry(t *testing.T) {
	now := time.Unix(10000, 0)
	s, tpl := objects()
	c := fakeAPI(t, s, tpl)
	r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	key := client.ObjectKeyFromObject(s)
	for i := range 3 {
		step(t, r, key)
		pod := &core.Pod{}
		fetch(t, c, key, pod)
		// The API server assigns a fresh UID for each create. The fake client leaves it empty.
		pod.UID = types.UID(fmt.Sprint(i))
		if err := c.Update(t.Context(), pod); err != nil {
			t.Fatal(err)
		}
		pod.Status.Phase = core.PodFailed
		if err := c.Status().Update(t.Context(), pod); err != nil {
			t.Fatal(err)
		}
		step(t, r, key)
		res := step(t, r, key)
		st := assertPhase(t, c, key, api.PhaseFailed)
		expected := (5 * time.Second) << i
		if res.RequeueAfter != expected || (i == 2 && st.Status.Message != "repeated pod failures: pod failed") {
			t.Fatal(res, st.Status.Message)
		}
		now = now.Add(expected)
		step(t, r, key)
	}
}

func TestFleetRetirementAndRetention(t *testing.T) {
	s, tpl := objects()
	f := fleet()
	s.OwnerReferences = owner(f, "ServerFleet")
	s.Spec.Kind = api.KindMinigame
	c := fakeAPI(t, s, tpl)
	now := time.Unix(10000, 0)
	r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	key := client.ObjectKeyFromObject(s)
	step(t, r, key)
	editServer(t, c, key, func(s *api.MinecraftServer) {
		s.Spec.Lifecycle.DesiredState = api.DesiredTerminated
		s.Annotations[fleetScaleDown] = "true"
		s.Annotations[api.AnnotationPlayers] = "0"
	})
	step(t, r, key)
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationGameState] = "IN_GAME" })
	step(t, r, key)
	current := &api.MinecraftServer{}
	fetch(t, c, key, current)
	if current.Spec.Lifecycle.DesiredState != api.DesiredRunning || current.Annotations[retirementKey] != "" {
		t.Fatal("missed game start during scale-down")
	}
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationShutdownRequested] = "true" })
	step(t, r, key)
	step(t, r, key)
	step(t, r, key)
	assertPhase(t, c, key, api.PhaseDraining)
	now = now.Add(drainInterval)
	step(t, r, key)
	assertPhase(t, c, key, api.PhaseStopping)
	step(t, r, key)
	res := step(t, r, key)
	if res.RequeueAfter != terminalRetention {
		t.Fatal(res)
	}
	assertPhase(t, c, key, api.PhaseTerminated)
	now = now.Add(terminalRetention)
	step(t, r, key)
	if err := c.Get(t.Context(), key, &api.MinecraftServer{}); !kerrors.IsNotFound(err) {
		t.Fatal("retention cleanup", err)
	}
}

func TestForeignPodIsUntouched(t *testing.T) {
	s, tpl := objects()
	p, err := buildPod(s, tpl, testConfig)
	if err != nil {
		t.Fatal(err)
	}
	p.OwnerReferences = nil
	s.Spec.Lifecycle.DesiredState = api.DesiredTerminated
	c := fakeAPI(t, s, tpl, p)
	key := client.ObjectKeyFromObject(s)
	step(t, &ServerReconciler{Client: c, PodConfig: testConfig}, key)
	assertPhase(t, c, key, api.PhaseFailed)
	fetch(t, c, key, &core.Pod{})
}

func TestAdmittedPodDrift(t *testing.T) {
	s, tpl := objects()
	c := fakeAPI(t, s, tpl)
	r := &ServerReconciler{Client: c, PodConfig: testConfig}
	key := client.ObjectKeyFromObject(s)
	step(t, r, key)
	p := &core.Pod{}
	fetch(t, c, key, p)
	p.Spec.NodeName = "dedicated-1"
	if err := c.Update(t.Context(), p); err != nil {
		t.Fatal(err)
	}
	step(t, r, key)
	current := &api.MinecraftServer{}
	fetch(t, c, key, current)
	if current.Annotations[retirementKey] != "" {
		t.Fatal("scheduler binding treated as drift")
	}
	fetch(t, c, key, p)
	deadline := int64(42)
	p.Spec.ActiveDeadlineSeconds = &deadline
	if err := c.Update(t.Context(), p); err != nil {
		t.Fatal(err)
	}
	step(t, r, key)
	fetch(t, c, key, current)
	if current.Annotations[retirementKey] == "" {
		t.Fatal("admitted pod spec drift was missed")
	}
}

func TestPlayerArrivalDuringIdleDrain(t *testing.T) {
	s, tpl := objects()
	s.Spec.Kind = api.KindPersistent
	s.Spec.Persistence.Mode = api.PersistenceSnapshot
	s.Spec.Lifecycle.IdleTimeoutSeconds = 60
	c := fakeAPI(t, s, tpl, writerSecret(s))
	now := time.Unix(10000, 0)
	r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	key := client.ObjectKeyFromObject(s)
	step(t, r, key)
	p := &core.Pod{}
	fetch(t, c, key, p)
	p.Status.Conditions = []core.PodCondition{{Type: core.PodReady, Status: core.ConditionTrue}}
	if err := c.Status().Update(t.Context(), p); err != nil {
		t.Fatal(err)
	}
	step(t, r, key)
	now = now.Add(time.Minute)
	step(t, r, key)
	step(t, r, key)
	step(t, r, key)
	assertPhase(t, c, key, api.PhaseDraining)
	editServer(t, c, key, func(s *api.MinecraftServer) {
		s.Annotations[api.AnnotationPlayers] = "1"
		s.Annotations[api.AnnotationLastActivity] = now.Format(time.RFC3339)
	})
	step(t, r, key)
	step(t, r, key)
	current := assertPhase(t, c, key, api.PhaseReady)
	if current.Spec.Lifecycle.DesiredState != api.DesiredRunning || current.Annotations[retirementKey] != "" {
		t.Fatal("idle drain should be cancelled")
	}
}
