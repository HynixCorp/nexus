package operator

import (
	"context"
	"encoding/json"
	"errors"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/client/interceptor"
)

// podDelete is one pod delete request as the API server would have received it.
type podDelete struct {
	uid             types.UID // UID precondition
	version         string    // resourceVersion precondition
	liveVersion     string    // resourceVersion stored when the request arrived
	bound, finalize bool      // stored node binding and proof finalizer when the request arrived
}

// recordingAPI is fakeAPI with a log of pod deletes. beforeDelete runs ahead of each
// one, like a writer that reaches the API server between the operator's read and its delete.
func recordingAPI(t *testing.T, beforeDelete func(client.Client), objects ...client.Object) (client.Client, *[]podDelete) {
	t.Helper()
	scheme := runtime.NewScheme()
	for _, add := range []func(*runtime.Scheme) error{core.AddToScheme, rbac.AddToScheme, api.AddToScheme} {
		if err := add(scheme); err != nil {
			t.Fatal(err)
		}
	}
	deletes := &[]podDelete{}
	funcs := interceptor.Funcs{Delete: func(ctx context.Context, c client.WithWatch, obj client.Object, opts ...client.DeleteOption) error {
		if _, ok := obj.(*core.Pod); ok {
			if beforeDelete != nil {
				beforeDelete(c)
			}
			applied := &client.DeleteOptions{}
			applied.ApplyOptions(opts)
			live := &core.Pod{}
			if err := c.Get(ctx, client.ObjectKeyFromObject(obj), live); err != nil {
				return err
			}
			record := podDelete{liveVersion: live.ResourceVersion, bound: live.Spec.NodeName != "", finalize: hasProofFinalizer(live)}
			if pre := applied.Preconditions; pre != nil {
				if pre.UID != nil {
					record.uid = *pre.UID
				}
				if pre.ResourceVersion != nil {
					record.version = *pre.ResourceVersion
				}
			}
			*deletes = append(*deletes, record)
		}
		return c.Delete(ctx, obj, opts...)
	}}
	c := fake.NewClientBuilder().WithScheme(scheme).WithStatusSubresource(&api.MinecraftServer{}, &api.ServerFleet{}, &core.Pod{}).
		WithObjects(objects...).WithInterceptorFuncs(funcs).Build()
	return c, deletes
}

func snapshotWorld() (*api.MinecraftServer, *api.ServerTemplate) {
	s, tpl := objects()
	s.Spec.Kind = api.KindPersistent
	s.Spec.Persistence.Mode = api.PersistenceSnapshot
	return s, tpl
}

// assignUID gives the pod the identity a real API server assigns on create.
func assignUID(t *testing.T, c client.Client, key client.ObjectKey, uid types.UID) {
	t.Helper()
	p := &core.Pod{}
	fetch(t, c, key, p)
	p.UID = uid
	if err := c.Update(t.Context(), p); err != nil {
		t.Fatal(err)
	}
}

func bind(t *testing.T, c client.Client, key client.ObjectKey) {
	t.Helper()
	p := &core.Pod{}
	fetch(t, c, key, p)
	p.Spec.NodeName = "node-1"
	if err := c.Update(t.Context(), p); err != nil {
		t.Fatal(err)
	}
}

// settle reconciles until the server reaches the phase and its retirement record is closed.
func settle(t *testing.T, r *ServerReconciler, c client.Client, key client.ObjectKey, want api.ServerPhase) *api.MinecraftServer {
	t.Helper()
	s := &api.MinecraftServer{}
	for range 20 {
		step(t, r, key)
		fetch(t, c, key, s)
		if s.Status.Phase == want && s.Annotations[retirementKey] == "" {
			return s
		}
	}
	t.Fatalf("phase=%s want %s (%s)", s.Status.Phase, want, s.Status.Message)
	return nil
}

func retirementConfirmed(t *testing.T, s *api.MinecraftServer) bool {
	t.Helper()
	cond := meta.FindStatusCondition(s.Status.Conditions, ConditionRetirementConfirmed)
	if cond == nil {
		t.Fatal("missing RetirementConfirmed condition")
	}
	if cond.ObservedGeneration != s.Generation {
		t.Fatalf("RetirementConfirmed observed generation %d, want %d", cond.ObservedGeneration, s.Generation)
	}
	return cond.Status == metav1.ConditionTrue
}

func hasEnv(p *core.Pod, name string) bool {
	for _, e := range p.Spec.Containers[0].Env {
		if e.Name == name {
			return true
		}
	}
	return false
}

func TestNeverStartedSnapshotPodRetiresWithoutReceipt(t *testing.T) {
	for _, tc := range []struct {
		name     string
		desired  api.DesiredState
		want     api.ServerPhase
		previous *api.SnapshotRef
	}{
		{"owner stop keeps the committed snapshot", api.DesiredHibernated, api.PhaseHibernated, &api.SnapshotRef{Key: "committed", Kind: "final"}},
		{"owner stop before the first boot", api.DesiredHibernated, api.PhaseHibernated, nil},
		{"server deletion", api.DesiredTerminated, api.PhaseTerminated, &api.SnapshotRef{Key: "committed", Kind: "final"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			now := time.Unix(10000, 0)
			s, tpl := snapshotWorld()
			s.Status.LastSnapshot = tc.previous
			c, deletes := recordingAPI(t, nil, s, tpl, writerSecret(s))
			key := client.ObjectKeyFromObject(s)
			manifestReads := 0
			// The snapshot store is down for the whole test. A never-started pod must not depend on it.
			newLeader := func() *ServerReconciler {
				return &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now },
					Manifest: func(context.Context, string, string) (api.SnapshotRef, error) {
						manifestReads++
						return api.SnapshotRef{}, errors.New("snapshot store unavailable")
					}}
			}
			r := newLeader()
			step(t, r, key)
			assignUID(t, c, key, "pod-1")
			step(t, r, key)
			if pending := assertPhase(t, c, key, api.PhasePending); retirementConfirmed(t, pending) {
				t.Fatal("retirement confirmed while the pod exists")
			}
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = tc.desired })
			step(t, r, key) // open the retirement record
			step(t, r, key)
			if draining := assertPhase(t, c, key, api.PhaseDraining); retirementConfirmed(t, draining) {
				t.Fatal("retirement confirmed during the drain interval")
			}
			now = now.Add(drainInterval)

			// Every step is taken by a new leader. The proof must live in the API objects.
			step(t, newLeader(), key)
			p := &core.Pod{}
			fetch(t, c, key, p)
			if !hasProofFinalizer(p) || p.DeletionTimestamp != nil || len(*deletes) != 0 {
				t.Fatal("the proof finalizer must precede the delete", p.Finalizers, *deletes)
			}
			step(t, newLeader(), key)
			if len(*deletes) != 1 {
				t.Fatal("deletes", *deletes)
			}
			if d := (*deletes)[0]; d.uid != "pod-1" || d.version == "" || d.version != d.liveVersion || d.bound || !d.finalize {
				t.Fatalf("delete was not fenced on the observed unbound pod: %+v", d)
			}
			fetch(t, c, key, p)
			current := &api.MinecraftServer{}
			fetch(t, c, key, current)
			if p.DeletionTimestamp == nil || !hasProofFinalizer(p) || retirementConfirmed(t, current) {
				t.Fatal("the pod must stay observable until the proof is recorded")
			}
			step(t, newLeader(), key)
			fetch(t, c, key, p)
			fetch(t, c, key, current)
			var record retirement
			mustJSON(t, current.Annotations[retirementKey], &record)
			if !record.NeverStarted || !hasProofFinalizer(p) {
				t.Fatal("proof must be recorded before the finalizer is released", record, p.Finalizers)
			}

			retired := settle(t, newLeader(), c, key, tc.want)
			if err := c.Get(t.Context(), key, &core.Pod{}); !kerrors.IsNotFound(err) {
				t.Fatal("pod was retained", err)
			}
			if !retirementConfirmed(t, retired) || retired.Status.PodName != "" {
				t.Fatal("retirement was not confirmed", retired.Status)
			}
			if got := retired.Status.LastSnapshot; (got == nil) != (tc.previous == nil) || (got != nil && got.Key != tc.previous.Key) {
				t.Fatal("the committed snapshot must stay current", got)
			}
			if retired.Annotations[api.AnnotationSaveRequest] != "" || manifestReads != 0 || len(*deletes) != 1 {
				t.Fatal("never-started retirement used the receipt path", retired.Annotations, manifestReads, *deletes)
			}
			// The settled state survives further reconciles.
			step(t, newLeader(), key)
			if !retirementConfirmed(t, assertPhase(t, c, key, tc.want)) {
				t.Fatal("confirmation was lost")
			}
			if tc.desired != api.DesiredHibernated {
				return
			}
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = api.DesiredRunning })
			// The same reconcile withdraws the confirmation and then creates the pod.
			step(t, newLeader(), key)
			fetch(t, c, key, p)
			if retirementConfirmed(t, assertPhase(t, c, key, api.PhasePending)) {
				t.Fatal("a woken server still reports a confirmed retirement")
			}
			if hasEnv(p, "NEXUS_REQUIRE_SNAPSHOT") != (tc.previous != nil) {
				t.Fatal("wake must restore exactly the snapshot that was committed before")
			}
		})
	}
}

func mustJSON(t *testing.T, raw string, into *retirement) {
	t.Helper()
	if err := json.Unmarshal([]byte(raw), into); err != nil {
		t.Fatal(err, raw)
	}
}

func TestSchedulerBindingReturnsPodToReceiptPath(t *testing.T) {
	for _, tc := range []struct {
		name string
		// duringDelete moves the binding from before the operator's read to between
		// that read and its delete.
		duringDelete bool
	}{
		{"bound after the finalizer was placed", false},
		{"bound between the read and the delete", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			now := time.Unix(10000, 0)
			s, tpl := snapshotWorld()
			key := client.ObjectKeyFromObject(s)
			race := false
			c, deletes := recordingAPI(t, func(c client.Client) {
				if race {
					race = false
					bind(t, c, key)
				}
			}, s, tpl, writerSecret(s))
			r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now },
				Manifest: func(context.Context, string, string) (api.SnapshotRef, error) {
					return api.SnapshotRef{}, errors.New("snapshot store unavailable")
				}}
			step(t, r, key)
			assignUID(t, c, key, "pod-1")
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = api.DesiredHibernated })
			step(t, r, key)
			now = now.Add(drainInterval)
			step(t, r, key) // place the finalizer
			if tc.duringDelete {
				race = true
			} else {
				bind(t, c, key)
			}
			for range 6 {
				step(t, r, key)
			}
			if tc.duringDelete {
				if len(*deletes) != 1 || (*deletes)[0].version == (*deletes)[0].liveVersion || !(*deletes)[0].bound {
					t.Fatalf("expected one delete rejected by its resourceVersion precondition: %+v", *deletes)
				}
			} else if len(*deletes) != 0 {
				t.Fatalf("a bound pod must not be deleted without a receipt: %+v", *deletes)
			}
			p := &core.Pod{}
			fetch(t, c, key, p)
			if p.DeletionTimestamp != nil || hasProofFinalizer(p) {
				t.Fatal("bound pod must survive without the proof finalizer", p.DeletionTimestamp, p.Finalizers)
			}
			current := assertPhase(t, c, key, api.PhaseHibernating)
			var record retirement
			mustJSON(t, current.Annotations[retirementKey], &record)
			if record.NeverStarted || current.Annotations[api.AnnotationSaveRequest] != record.ID || retirementConfirmed(t, current) {
				t.Fatal("bound pod must wait for its final receipt", record, current.Annotations)
			}
		})
	}
}

func TestStorageOutageRetainsPodWithBackoff(t *testing.T) {
	now := time.Unix(10000, 0)
	s, tpl := snapshotWorld()
	s.Status.LastSnapshot = &api.SnapshotRef{Key: "committed", Kind: "final"}
	c, deletes := recordingAPI(t, nil, s, tpl, writerSecret(s))
	key := client.ObjectKeyFromObject(s)
	outage := errors.New("snapshot store unavailable")
	var receipt api.SnapshotRef
	newLeader := func() *ServerReconciler {
		return &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now },
			Manifest: func(context.Context, string, string) (api.SnapshotRef, error) { return receipt, outage }}
	}
	r := newLeader()
	step(t, r, key)
	assignUID(t, c, key, "pod-1")
	bind(t, c, key)
	editServer(t, c, key, func(s *api.MinecraftServer) {
		s.Annotations[api.AnnotationAgentState] = "running"
		s.Spec.Lifecycle.DesiredState = api.DesiredHibernated
	})
	step(t, r, key)
	now = now.Add(drainInterval)
	step(t, r, key) // request the final save
	current := &api.MinecraftServer{}
	fetch(t, c, key, current)
	id := current.Annotations[api.AnnotationSaveRequest]
	if id == "" {
		t.Fatal("no save request", current.Annotations)
	}

	// The schedule depends only on the persisted drain deadline, so it survives leader changes.
	for _, tc := range []struct{ waited, retry time.Duration }{
		{0, 5 * time.Second}, {5 * time.Second, 10 * time.Second}, {15 * time.Second, 20 * time.Second},
		{35 * time.Second, 40 * time.Second}, {75 * time.Second, time.Minute}, {6 * time.Hour, time.Minute},
	} {
		at := now.Add(tc.waited)
		leader := newLeader()
		leader.Now = func() time.Time { return at }
		if res := step(t, leader, key); res.RequeueAfter != tc.retry {
			t.Fatalf("after %s: retry in %s, want %s", tc.waited, res.RequeueAfter, tc.retry)
		}
		waiting := assertPhase(t, c, key, api.PhaseHibernating)
		fetch(t, c, key, &core.Pod{})
		if retirementConfirmed(t, waiting) || waiting.Status.LastSnapshot.Key != "committed" || len(*deletes) != 0 {
			t.Fatal("an outage must keep the pod and the committed snapshot", waiting.Status, *deletes)
		}
	}

	// The node is lost during the outage. The world is not declared hibernated without its receipt.
	p := &core.Pod{}
	fetch(t, c, key, p)
	if err := c.Delete(t.Context(), p); err != nil {
		t.Fatal(err)
	}
	*deletes = nil
	for _, tc := range []struct{ waited, retry time.Duration }{
		{0, 15 * time.Second}, {15 * time.Second, 30 * time.Second}, {45 * time.Second, time.Minute}, {time.Hour, time.Minute},
	} {
		at := now.Add(tc.waited)
		leader := newLeader()
		leader.Now = func() time.Time { return at }
		if res := step(t, leader, key); res.RequeueAfter != tc.retry {
			t.Fatalf("pod lost, after %s: retry in %s, want %s", tc.waited, res.RequeueAfter, tc.retry)
		}
		lost := assertPhase(t, c, key, api.PhaseFailed)
		if retirementConfirmed(t, lost) || lost.Status.PodName != "" || lost.Status.LastSnapshot.Key != "committed" {
			t.Fatal("an unverified save must not confirm retirement", lost.Status)
		}
	}

	// Storage returns with the receipt the agent committed before the node was lost.
	outage, receipt = nil, api.SnapshotRef{Key: "final", Kind: "final", RetirementID: id, PodUID: "pod-1"}
	recovered := settle(t, newLeader(), c, key, api.PhaseHibernated)
	if !retirementConfirmed(t, recovered) || recovered.Status.LastSnapshot.Key != "final" {
		t.Fatal("verified receipt must confirm retirement", recovered.Status)
	}
}

func TestProofFinalizerIsNeverStranded(t *testing.T) {
	t.Run("owner deleted", func(t *testing.T) {
		s, tpl := snapshotWorld()
		p, err := buildPod(s, tpl, testConfig)
		if err != nil {
			t.Fatal(err)
		}
		p.Finalizers = []string{proofFinalizer}
		c := fakeAPI(t, p)
		key := client.ObjectKeyFromObject(p)
		if err := c.Delete(t.Context(), p); err != nil {
			t.Fatal(err)
		}
		fetch(t, c, key, &core.Pod{}) // held by the finalizer
		step(t, &ServerReconciler{Client: c, PodConfig: testConfig}, key)
		if err := c.Get(t.Context(), key, &core.Pod{}); !kerrors.IsNotFound(err) {
			t.Fatal("orphaned pod kept the proof finalizer", err)
		}
	})
	t.Run("retirement cancelled", func(t *testing.T) {
		s, tpl := snapshotWorld()
		c := fakeAPI(t, s, tpl, writerSecret(s))
		key := client.ObjectKeyFromObject(s)
		r := &ServerReconciler{Client: c, PodConfig: testConfig}
		step(t, r, key)
		p := &core.Pod{}
		fetch(t, c, key, p)
		p.UID = "pod-1"
		p.Finalizers = []string{proofFinalizer}
		if err := c.Update(t.Context(), p); err != nil {
			t.Fatal(err)
		}
		step(t, r, key)
		fetch(t, c, key, p)
		if hasProofFinalizer(p) || p.DeletionTimestamp != nil {
			t.Fatal("finalizer outlived its retirement", p.Finalizers)
		}
	})
}

// A pod that never reached a node has no agent to acknowledge a drain. Its emptiness
// follows from the missing binding, which the fenced delete re-checks.
func TestNeverStartedPodIsReplacedOnDrift(t *testing.T) {
	for _, tc := range []struct {
		name     string
		snapshot bool
	}{{"snapshot", true}, {"ephemeral", false}} {
		t.Run(tc.name, func(t *testing.T) {
			now := time.Unix(10000, 0)
			s, tpl := objects()
			extra := []client.Object{s, tpl}
			if tc.snapshot {
				s, tpl = snapshotWorld()
				s.Status.LastSnapshot = &api.SnapshotRef{Key: "committed", Kind: "final"}
				extra = []client.Object{s, tpl, writerSecret(s)}
			}
			c, deletes := recordingAPI(t, nil, extra...)
			key := client.ObjectKeyFromObject(s)
			r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
			step(t, r, key)
			assignUID(t, c, key, "pod-1")
			step(t, r, key)
			// The owner shrinks a server that did not fit on any node.
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.MemoryMB = 777 })
			step(t, r, key) // open the retirement record
			step(t, r, key)
			assertPhase(t, c, key, api.PhaseDraining)
			now = now.Add(drainInterval)
			p := &core.Pod{}
			for range 12 {
				step(t, r, key)
				if err := c.Get(t.Context(), key, p); err == nil && p.UID != "pod-1" {
					break
				}
			}
			if p.UID == "pod-1" || p.Spec.Containers[0].Resources.Limits.Memory().Value() != 777<<20 {
				t.Fatal("unschedulable pod was not replaced", p.UID, p.Spec.Containers[0].Resources.Limits)
			}
			if len(*deletes) != 1 || (*deletes)[0].uid != "pod-1" || (*deletes)[0].version != (*deletes)[0].liveVersion || (*deletes)[0].finalize != tc.snapshot {
				t.Fatalf("replacement was not fenced: %+v", *deletes)
			}
			replaced := settle(t, r, c, key, api.PhasePending)
			if replaced.Spec.Lifecycle.DesiredState == api.DesiredHibernated || replaced.Annotations[api.AnnotationSaveRequest] != "" {
				t.Fatal("drift replacement changed the lifecycle", replaced.Spec.Lifecycle, replaced.Annotations)
			}
			if tc.snapshot && (replaced.Status.LastSnapshot.Key != "committed" || !hasEnv(p, "NEXUS_REQUIRE_SNAPSHOT")) {
				t.Fatal("replacement must restore the committed snapshot", replaced.Status.LastSnapshot)
			}
		})
	}
}

// A started pod keeps the request-bound drain acknowledgement from review 2 #3.
func TestStartedPodStillNeedsDrainAck(t *testing.T) {
	now := time.Unix(10000, 0)
	s, tpl := snapshotWorld()
	c, deletes := recordingAPI(t, nil, s, tpl, writerSecret(s))
	key := client.ObjectKeyFromObject(s)
	r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
	step(t, r, key)
	assignUID(t, c, key, "pod-1")
	bind(t, c, key)
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationPlayers] = "0" })
	step(t, r, key)
	editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.MemoryMB = 777 })
	step(t, r, key)
	now = now.Add(time.Hour)
	for range 6 {
		step(t, r, key)
	}
	waiting := assertPhase(t, c, key, api.PhaseDraining)
	if waiting.Annotations[api.AnnotationSaveRequest] != "" || len(*deletes) != 0 {
		t.Fatal("bound pod retired on a stale zero count", waiting.Annotations, *deletes)
	}
}
