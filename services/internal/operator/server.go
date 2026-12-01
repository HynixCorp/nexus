package operator

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/recorder"
)

const (
	retirementKey     = domain + "retirement"
	failureUID        = domain + "failed-pod"
	failureCount      = domain + "failure-count"
	retryTime         = domain + "retry-at"
	drainInterval     = 5 * time.Second
	terminalRetention = time.Minute
)

// ServerReconciler owns MinecraftServer status, runtime pods and per-server agent identities.
type ServerReconciler struct {
	client.Client
	Reader    client.Reader
	PodConfig PodConfig
	Events    recorder.EventRecorder
	Now       func() time.Time
}

type serverRun struct {
	*ServerReconciler
	ctx    context.Context
	server *api.MinecraftServer
	pod    *core.Pod
	status api.MinecraftServerStatus
	now    time.Time
}

// retirement persists the snapshot visible before SIGTERM, including across leadership changes.
type retirement struct {
	PodUID      types.UID
	Snapshot    bool
	PreviousKey string
	DeleteAfter time.Time
	Drift       bool
}

func (r *ServerReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	s := &api.MinecraftServer{}
	reader := r.Reader
	if reader == nil {
		reader = r.Client
	}
	if err := reader.Get(ctx, req.NamespacedName, s); err != nil {
		return ctrl.Result{}, client.IgnoreNotFound(err)
	}
	if s.DeletionTimestamp != nil {
		return ctrl.Result{}, nil
	}
	p := &core.Pod{}
	err := reader.Get(ctx, req.NamespacedName, p)
	if kerrors.IsNotFound(err) {
		p = nil
	} else if err != nil {
		return ctrl.Result{}, err
	}
	now := time.Now()
	if r.Now != nil {
		now = r.Now()
	}
	x := serverRun{ServerReconciler: r, ctx: ctx, server: s, now: now}
	if p != nil && !metav1.IsControlledBy(p, s) {
		x.status = observedStatus(s, nil, now)
		return x.report(api.PhaseFailed, "pod name is owned by another object", time.Minute)
	}
	x.pod = p
	x.status = observedStatus(s, p, now)
	return x.reconcile()
}

func (x *serverRun) report(phase api.ServerPhase, msg string, after time.Duration) (ctrl.Result, error) {
	s := x.server
	st := &x.status
	st.Phase = phase
	st.Message = msg
	setCondition(&st.Conditions, "Ready", phase == api.PhaseReady, string(phase), msg, s.Generation, x.now)
	setCondition(&st.Conditions, "Scheduled", x.pod != nil && (x.pod.Spec.NodeName != "" || podCondition(x.pod, core.PodScheduled)), string(phase), msg, s.Generation, x.now)
	setCondition(&st.Conditions, "Hibernated", phase == api.PhaseHibernated, string(phase), msg, s.Generation, x.now)
	setCondition(&st.Conditions, "Terminated", phase == api.PhaseTerminated, string(phase), msg, s.Generation, x.now)
	if !equality.Semantic.DeepEqual(s.Status, *st) {
		old := s.Status.Phase
		s.Status = *st.DeepCopy()
		if err := x.Status().Update(x.ctx, s); err != nil {
			return ctrl.Result{}, err
		}
		if old != phase && x.Events != nil {
			kind := core.EventTypeNormal
			if phase == api.PhaseFailed {
				kind = core.EventTypeWarning
			}
			x.Events.Eventf(s, nil, kind, string(phase), "Reconcile", "%s", msg)
		}
	}
	return ctrl.Result{RequeueAfter: after}, nil
}

func (x *serverRun) edit(fn func(*api.MinecraftServer)) (ctrl.Result, error) {
	s := x.server
	base := s.DeepCopy()
	if s.Annotations == nil {
		s.Annotations = map[string]string{}
	}
	fn(s)
	err := x.Patch(x.ctx, s, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{}))
	return ctrl.Result{RequeueAfter: time.Millisecond}, err
}

func (x *serverRun) reconcile() (ctrl.Result, error) {
	s, p := x.server, x.pod
	if raw := s.Annotations[retirementKey]; raw != "" {
		var r retirement
		if err := json.Unmarshal([]byte(raw), &r); err != nil {
			return x.report(api.PhaseFailed, "invalid retirement record", time.Minute)
		}
		return x.finishRetirement(r)
	}
	desired := s.Spec.Lifecycle.DesiredState
	if s.Annotations[api.AnnotationShutdownRequested] == "true" || (p != nil && p.Status.Phase == core.PodSucceeded && desired != api.DesiredHibernated) {
		if desired != api.DesiredTerminated {
			return x.setDesired(api.DesiredTerminated)
		}
	}
	stopping := desired == api.DesiredHibernated || desired == api.DesiredTerminated
	if stopping && p == nil {
		if desired == api.DesiredHibernated {
			if x.status.LastSnapshot == nil {
				return x.report(api.PhaseFailed, "no snapshot recorded for hibernation", 0)
			}
			return x.report(api.PhaseHibernated, "world saved and pod removed", 0)
		}
		return x.terminated()
	}
	if stopping {
		return x.beginRetirement(false)
	}
	if p == nil {
		return x.boot()
	}
	if p.DeletionTimestamp != nil {
		return x.report(api.PhaseStopping, "waiting for pod deletion", 0)
	}
	if reason := podFailure(p); reason != "" {
		return x.failedPod(reason)
	}
	if err := ensureAccess(x.ctx, x.Client, s); err != nil {
		return ctrl.Result{}, err
	}
	if s.Annotations[failureCount] != "" && podCondition(p, core.PodReady) {
		return x.edit(func(s *api.MinecraftServer) {
			delete(s.Annotations, failureCount)
			delete(s.Annotations, retryTime)
			delete(s.Annotations, failureUID)
		})
	}
	due, next := runPolicy(s, p, x.status, x.now)
	if due {
		if isSnapshot(p) {
			return x.setDesired(api.DesiredHibernated)
		}
		return x.setDesired(api.DesiredTerminated)
	}
	if s.Annotations[api.AnnotationDrainRequested] != "true" && p.Annotations[inputHash] != serverHash(s, x.PodConfig) && (!isSnapshot(p) || x.empty()) {
		want, err := x.desiredPod()
		if err != nil {
			return x.report(observedPhase(s, p), "runtime update deferred: "+err.Error(), sooner(next, 30*time.Second))
		}
		if p.Annotations[podHash] != want.Annotations[podHash] {
			return x.beginRetirement(true)
		}
		base := p.DeepCopy()
		if p.Annotations == nil {
			p.Annotations = map[string]string{}
		}
		p.Annotations[inputHash] = want.Annotations[inputHash]
		if err := x.Patch(x.ctx, p, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})); err != nil {
			return ctrl.Result{}, err
		}
	}
	phase := observedPhase(s, p)
	return x.report(phase, fmt.Sprintf("pod %s is %s", p.Name, phase), next)
}

func sooner(d, cap time.Duration) time.Duration {
	if d <= 0 || d > cap {
		return cap
	}
	return d
}

func (x *serverRun) empty() bool {
	n, err := strconv.ParseInt(x.server.Annotations[api.AnnotationPlayers], 10, 32)
	return err == nil && n == 0
}

func (x *serverRun) setDesired(d api.DesiredState) (ctrl.Result, error) {
	return x.edit(func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = d })
}

func isSnapshot(p *core.Pod) bool {
	if len(p.Spec.Containers) > 0 {
		for _, e := range p.Spec.Containers[0].Env {
			if e.Name == "NEXUS_PERSISTENCE_MODE" {
				return e.Value == string(api.PersistenceSnapshot)
			}
		}
	}
	return false
}
func (x *serverRun) beginRetirement(drift bool) (ctrl.Result, error) {
	r := retirement{PodUID: x.pod.UID, Snapshot: isSnapshot(x.pod) && (drift || x.server.Spec.Lifecycle.DesiredState == api.DesiredHibernated), DeleteAfter: x.now.Add(drainInterval), Drift: drift}
	if ref := x.status.LastSnapshot; ref != nil {
		r.PreviousKey = ref.Key
	}
	b, _ := json.Marshal(r)
	return x.edit(func(s *api.MinecraftServer) {
		s.Annotations[retirementKey] = string(b)
		s.Annotations[api.AnnotationDrainRequested] = "true"
	})
}
func clearRun(s *api.MinecraftServer) {
	for _, k := range []string{retirementKey, api.AnnotationDrainRequested, api.AnnotationPlayers, api.AnnotationAgentState, api.AnnotationGameState, api.AnnotationShutdownRequested} {
		delete(s.Annotations, k)
	}
}

func (x *serverRun) finishRetirement(r retirement) (ctrl.Result, error) {
	s, p := x.server, x.pod
	if p == nil {
		if r.Snapshot && (x.status.LastSnapshot == nil || x.status.LastSnapshot.Key == r.PreviousKey) && s.Spec.Lifecycle.DesiredState != api.DesiredTerminated {
			return x.report(api.PhaseFailed, "pod gone without a fresh final snapshot", 0)
		}
		if _, err := x.report(api.PhaseStopping, "pod removed", 0); err != nil {
			return ctrl.Result{}, err
		}
		return x.edit(clearRun)
	}
	if p.UID != r.PodUID {
		return x.report(api.PhaseFailed, "retiring pod UID changed unexpectedly", time.Minute)
	}
	if r.Drift && r.Snapshot && p.DeletionTimestamp == nil && !x.empty() && s.Spec.Lifecycle.DesiredState != api.DesiredHibernated && s.Spec.Lifecycle.DesiredState != api.DesiredTerminated {
		return x.edit(func(s *api.MinecraftServer) {
			delete(s.Annotations, retirementKey)
			delete(s.Annotations, api.AnnotationDrainRequested)
		})
	}
	if d := r.DeleteAfter.Sub(x.now); d > 0 && p.DeletionTimestamp == nil {
		return x.report(api.PhaseDraining, "agent asked to drain", d)
	}
	phase := api.PhaseStopping
	if r.Snapshot {
		phase = api.PhaseHibernating
	}
	if _, err := x.report(phase, "waiting for agent exit and pod removal", 0); err != nil {
		return ctrl.Result{}, err
	}
	if p.DeletionTimestamp == nil {
		return ctrl.Result{}, x.removePod()
	}
	return ctrl.Result{}, nil
}
func (x *serverRun) removePod() error {
	p := x.pod
	return client.IgnoreNotFound(x.Delete(x.ctx, p, client.Preconditions{UID: &p.UID, ResourceVersion: &p.ResourceVersion}))
}

func (x *serverRun) terminated() (ctrl.Result, error) {
	if _, err := x.report(api.PhaseTerminated, "server terminated", 0); err != nil {
		return ctrl.Result{}, err
	}
	owner := metav1.GetControllerOf(x.server)
	if owner != nil && owner.Kind == "ServerFleet" && owner.APIVersion == api.GroupVersion.String() {
		since := meta.FindStatusCondition(x.status.Conditions, "Terminated").LastTransitionTime
		if d := since.Add(terminalRetention).Sub(x.now); d > 0 {
			return ctrl.Result{RequeueAfter: d}, nil
		}
		return ctrl.Result{}, client.IgnoreNotFound(x.Delete(x.ctx, x.server, client.Preconditions{UID: &x.server.UID, ResourceVersion: &x.server.ResourceVersion}))
	}
	return ctrl.Result{}, nil
}
func (x *serverRun) desiredPod() (*core.Pod, error) {
	t := &api.ServerTemplate{}
	if err := x.Get(x.ctx, client.ObjectKey{Namespace: x.server.Namespace, Name: x.server.Spec.TemplateRef}, t); err != nil {
		return nil, err
	}
	return buildPod(x.server, t, x.PodConfig)
}
func (x *serverRun) boot() (ctrl.Result, error) {
	s := x.server
	for _, k := range []string{api.AnnotationDrainRequested, api.AnnotationPlayers, api.AnnotationAgentState, api.AnnotationGameState} {
		if _, ok := s.Annotations[k]; ok {
			return x.edit(clearRun)
		}
	}
	p, err := x.desiredPod()
	if err != nil {
		return x.report(api.PhaseFailed, "cannot build pod: "+err.Error(), 30*time.Second)
	}
	if err := ensureAccess(x.ctx, x.Client, s); err != nil {
		return ctrl.Result{}, err
	}
	// Clear per-run clocks before creating a new pod. Never reuse idle time from the sleeping run.
	x.status.ReadyTime = nil
	x.status.StartedTime = nil
	if _, err := x.report(api.PhasePending, "creating runtime pod", 0); err != nil {
		return ctrl.Result{}, err
	}
	return ctrl.Result{}, x.Create(x.ctx, p)
}

func (x *serverRun) failedPod(reason string) (ctrl.Result, error) {
	s := x.server
	count, _ := strconv.Atoi(s.Annotations[failureCount])
	if s.Annotations[failureUID] != string(x.pod.UID) || s.Annotations[retryTime] == "" {
		count = min(max(1, count+1), 7)
		delay := min(5*time.Second<<(count-1), 5*time.Minute)
		return x.edit(func(s *api.MinecraftServer) {
			s.Annotations[failureCount] = strconv.Itoa(count)
			s.Annotations[failureUID] = string(x.pod.UID)
			s.Annotations[retryTime] = x.now.Add(delay).UTC().Format(time.RFC3339Nano)
		})
	}
	deadline, _ := time.Parse(time.RFC3339Nano, s.Annotations[retryTime])
	if count >= 3 {
		reason = "repeated pod failures: " + reason
	}
	if d := deadline.Sub(x.now); d > 0 {
		return x.report(api.PhaseFailed, reason, d)
	}
	if _, err := x.report(api.PhaseFailed, reason, 0); err != nil {
		return ctrl.Result{}, err
	}
	return ctrl.Result{}, x.removePod()
}
