package operator

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/google/uuid"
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
	retirementKey        = domain + "retirement"
	failureUID           = domain + "failed-pod"
	failureCount         = domain + "failure-count"
	retryTime            = domain + "retry-at"
	drainInterval        = 5 * time.Second
	terminalRetention    = time.Minute
	policyStop           = domain + "policy-stop"
	stableInterval       = 5 * time.Minute
	restartOnRecycle     = domain + "restart-on-recycle"
	lifetimeWaitForEmpty = domain + "lifetime-wait-for-empty"
	hardLifetimeSuffix   = ":hard-lifetime"
	fleetScaleDown       = domain + "fleet-scale-down"
)

// ServerReconciler owns MinecraftServer status, runtime pods and per-server agent identities.
type ServerReconciler struct {
	client.Client
	Manifest  func(context.Context, string, string) (api.SnapshotRef, error)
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

// retirement pins the retiring pod and the manifest location across spec changes and leader elections.
type retirement struct {
	PodUID             types.UID
	Snapshot           bool
	ID, Bucket, Prefix string
	DeleteAfter        time.Time
	Drift              bool
	// NeverStarted records a fenced delete of a pod that was never bound to a node.
	NeverStarted bool `json:",omitempty"`
}

// Reconcile advances one server from its observed state toward the requested lifecycle state.
func (r *ServerReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	s := &api.MinecraftServer{}
	reader := r.Reader
	if reader == nil {
		reader = r.Client
	}
	serverErr := reader.Get(ctx, req.NamespacedName, s)
	if serverErr != nil && !kerrors.IsNotFound(serverErr) {
		return ctrl.Result{}, serverErr
	}
	p := &core.Pod{}
	err := reader.Get(ctx, req.NamespacedName, p)
	if kerrors.IsNotFound(err) {
		p = nil
	} else if err != nil {
		return ctrl.Result{}, err
	}
	// Owner deletion ends every retirement. It must not strand a pod behind the proof finalizer.
	ownerGone := serverErr != nil || s.DeletionTimestamp != nil
	if ownerGone || (p != nil && p.DeletionTimestamp != nil && !metav1.IsControlledBy(p, s)) {
		if p != nil && hasProofFinalizer(p) {
			return ctrl.Result{}, releaseProofFinalizer(ctx, r.Client, p)
		}
		if ownerGone {
			return ctrl.Result{}, nil
		}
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
	scheduled := false
	reason, detail := string(phase), msg
	if x.pod != nil {
		scheduled = x.pod.Spec.NodeName != "" || podCondition(x.pod, core.PodScheduled)
		for _, c := range x.pod.Status.Conditions {
			if c.Type == core.PodScheduled && c.Reason != "" {
				reason, detail = c.Reason, c.Message
				break
			}
		}
	}
	setCondition(&st.Conditions, "Scheduled", scheduled, reason, detail, s.Generation, x.now)
	setCondition(&st.Conditions, "Hibernated", phase == api.PhaseHibernated, string(phase), msg, s.Generation, x.now)
	setCondition(&st.Conditions, "Terminated", phase == api.PhaseTerminated, string(phase), msg, s.Generation, x.now)
	// x.pod is nil only when the uncached read found no pod with the server's name.
	confirmed := x.pod == nil && (phase == api.PhaseHibernated || phase == api.PhaseTerminated)
	setCondition(&st.Conditions, ConditionRetirementConfirmed, confirmed, string(phase), msg, s.Generation, x.now)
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
	if p != nil && hasProofFinalizer(p) && s.Annotations[retirementKey] == "" {
		// The retirement that placed the finalizer was cancelled.
		return ctrl.Result{RequeueAfter: time.Millisecond}, releaseProofFinalizer(x.ctx, x.Client, p)
	}
	if s.Annotations[api.AnnotationSaveRequest] == "" && s.Annotations[fleetScaleDown] == "true" && p != nil && p.DeletionTimestamp == nil && s.Annotations[api.AnnotationShutdownRequested] != "true" {
		n, g := memberState(s)
		if n > 0 || s.Status.Players > 0 || activeMatch(g) || activeMatch(s.Status.GameState) {
			return x.edit(func(s *api.MinecraftServer) {
				s.Spec.Lifecycle.DesiredState = api.DesiredRunning
				delete(s.Annotations, fleetScaleDown)
				clearDrain(s)
			})
		}
	}
	if s.Annotations[api.AnnotationSaveRequest] == "" && p != nil && p.DeletionTimestamp == nil && s.Annotations[policyStop] != "" && strings.TrimSuffix(s.Annotations[policyStop], hardLifetimeSuffix) == string(s.Spec.Lifecycle.DesiredState) && s.Annotations[api.AnnotationShutdownRequested] != "true" {
		due, _, _ := x.policy()
		if !due || (x.policyRequiresEmpty() && x.status.Players > 0) {
			return x.edit(func(s *api.MinecraftServer) {
				s.Spec.Lifecycle.DesiredState = api.DesiredRunning
				delete(s.Annotations, policyStop)
				clearDrain(s)
			})
		}
	}
	if raw := s.Annotations[retirementKey]; raw != "" {
		var r retirement
		if err := json.Unmarshal([]byte(raw), &r); err != nil {
			return x.report(api.PhaseFailed, "invalid retirement record", time.Minute)
		}
		return x.finishRetirement(r)
	}
	desired := s.Spec.Lifecycle.DesiredState
	stopping := desired == api.DesiredHibernated || desired == api.DesiredTerminated
	if !stopping && p != nil && (s.Annotations[api.AnnotationShutdownRequested] == "true" || p.Status.Phase == core.PodSucceeded) {
		if s.Annotations[workload.OfficialRealmAnnotation] != "" {
			return x.beginRetirement(false)
		}
		if isSnapshot(p) {
			if s.Annotations[restartOnRecycle] == "true" {
				return x.beginRetirement(false)
			}
			return x.setDesired(api.DesiredHibernated)
		}
		return x.setDesired(api.DesiredTerminated)
	}
	if stopping && p == nil {
		if desired == api.DesiredHibernated {
			// A world retired before its first boot is Hibernated with no snapshot.
			if s.Status.Phase != api.PhaseHibernated || (s.Status.LastSnapshot == nil && !meta.IsStatusConditionTrue(s.Status.Conditions, ConditionRetirementConfirmed)) {
				return x.report(api.PhaseFailed, "no snapshot recorded for hibernation", 0)
			}
			return x.report(api.PhaseHibernated, "world hibernated and pod removed", 0)
		}
		return x.terminated()
	}
	if stopping {
		if desired == api.DesiredHibernated && !isSnapshot(p) {
			return x.report(api.PhaseFailed, "only Snapshot servers can hibernate", 0)
		}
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
	due, next, requiresEmpty := x.policy()
	if due {
		d := api.DesiredTerminated
		if isSnapshot(p) {
			d = api.DesiredHibernated
		}
		return x.edit(func(s *api.MinecraftServer) {
			s.Spec.Lifecycle.DesiredState = d
			s.Annotations[policyStop] = string(d)
			if !requiresEmpty {
				s.Annotations[policyStop] += hardLifetimeSuffix
			}
		})
	}
	if s.Annotations[failureCount] != "" && podCondition(p, core.PodReady) && x.status.ReadyTime != nil {
		stableIn := x.status.ReadyTime.Add(stableInterval).Sub(x.now)
		if stableIn <= 0 {
			return x.edit(func(s *api.MinecraftServer) {
				delete(s.Annotations, failureCount)
				delete(s.Annotations, retryTime)
				delete(s.Annotations, failureUID)
			})
		}
		next = sooner(next, stableIn)
	}
	return x.reconcileRuntime(next)
}

func (x *serverRun) policy() (bool, time.Duration, bool) {
	return runPolicy(x.pod, x.status, x.now, x.server.Annotations[lifetimeWaitForEmpty] == "true")
}

func (x *serverRun) policyRequiresEmpty() bool {
	marker := x.server.Annotations[policyStop]
	return marker != "" && (!strings.HasSuffix(marker, hardLifetimeSuffix) || x.server.Annotations[lifetimeWaitForEmpty] == "true")
}

func (x *serverRun) reconcileRuntime(next time.Duration) (ctrl.Result, error) {
	s, p := x.server, x.pod
	imageChanged := p.Annotations[admittedHash] == "" && len(p.Spec.Containers) > 0 && p.Annotations[launchImage] != "" && p.Annotations[launchImage] != p.Spec.Containers[0].Image
	liveChanged := imageChanged || (p.Annotations[admittedHash] != "" && p.Annotations[admittedHash] != liveHash(p))
	changed := p.Annotations[inputHash] != serverHash(s, x.PodConfig) || liveChanged || p.Annotations[podHash] == ""
	if changed && s.Annotations[api.AnnotationDrainRequested] != "true" && x.mayReplace() {
		want, err := x.desiredPod()
		if err != nil {
			return x.report(observedPhase(s, p), "runtime update deferred: "+err.Error(), sooner(next, 30*time.Second))
		}
		if liveChanged || p.Annotations[podHash] != want.Annotations[podHash] {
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
	if p.Annotations[admittedHash] == "" {
		if err := x.pinAdmitted(p); err != nil {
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

func activeMatch(state string) bool { return state == "STARTING" || state == "IN_GAME" }

func (x *serverRun) mayReplace() bool {
	if x.server.Annotations[api.AnnotationForceUpdate] == "true" {
		return true
	}
	n, g := memberState(x.server)
	return n == 0 && !activeMatch(g) && (!isSnapshot(x.pod) || x.empty() || x.neverStarted())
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
	r := retirement{ID: uuid.NewString(), PodUID: x.pod.UID, Snapshot: isSnapshot(x.pod), DeleteAfter: x.now.Add(drainInterval), Drift: drift}
	if r.Snapshot {
		for _, e := range x.pod.Spec.Containers[0].Env {
			switch e.Name {
			case "NEXUS_S3_BUCKET":
				r.Bucket = strings.ReplaceAll(e.Value, "$$", "$")
			case "NEXUS_SNAPSHOT_PREFIX":
				r.Prefix = strings.TrimSuffix(strings.ReplaceAll(e.Value, "$$", "$"), "/")
			}
		}
	}
	b, _ := json.Marshal(r)
	return x.edit(func(s *api.MinecraftServer) {
		clearDrain(s)
		s.Annotations[retirementKey] = string(b)
		s.Annotations[api.AnnotationRetirementID] = r.ID
		s.Annotations[api.AnnotationDrainRequested] = "true"
	})
}

func clearDrain(s *api.MinecraftServer) {
	for _, k := range []string{retirementKey, api.AnnotationDrainRequested, api.AnnotationDrainAck, api.AnnotationRetirementID, api.AnnotationSaveRequest} {
		delete(s.Annotations, k)
	}
}

func clearRun(s *api.MinecraftServer) {
	clearDrain(s)
	for _, k := range []string{policyStop, fleetScaleDown, api.AnnotationPlayers, api.AnnotationAgentState, api.AnnotationGameState, api.AnnotationShutdownRequested, api.AnnotationLastSnapshot} {
		delete(s.Annotations, k)
	}
}

// confirmSave only accepts a final manifest for this pod and this retirement.
// A pod annotation can be delayed, lost, or refer to a successful periodic backup.
func (x *serverRun) confirmSave(r retirement) error {
	if r.ID == "" || r.PodUID == "" || x.Manifest == nil {
		return fmt.Errorf("missing retirement identity or manifest reader")
	}
	ctx, cancel := context.WithTimeout(x.ctx, 5*time.Second)
	defer cancel()
	ref, err := x.Manifest(ctx, r.Bucket, r.Prefix)
	if err != nil {
		return err
	}
	if ref.Key == "" || ref.PodUID != string(r.PodUID) || ref.RetirementID != r.ID || (ref.Kind != "final" && ref.Kind != "restore-unchanged") {
		return fmt.Errorf("waiting for final manifest for pod %s, retirement %s", r.PodUID, r.ID)
	}
	x.status.LastSnapshot = &ref
	return nil
}

func (x *serverRun) finishRetirement(r retirement) (ctrl.Result, error) {
	s, p := x.server, x.pod
	if p == nil {
		if (r.Snapshot && !r.NeverStarted) || (r.ID == "" && (s.Spec.Kind == api.KindPersistent || s.Spec.Persistence.Mode == api.PersistenceSnapshot)) {
			if err := x.confirmSave(r); err != nil {
				return x.report(api.PhaseFailed, "pod gone before verified save: "+err.Error(), r.retryAfter(x.now, 15*time.Second))
			}
		}
		phase, msg := api.PhasePending, "pod removed"
		if r.NeverStarted {
			msg = "never-started pod removed; the previous snapshot stays current"
		}
		switch s.Spec.Lifecycle.DesiredState {
		case api.DesiredHibernated:
			if r.Snapshot && (r.NeverStarted || x.status.LastSnapshot != nil) {
				phase = api.PhaseHibernated
			} else {
				phase = api.PhaseFailed
			}
		case api.DesiredTerminated:
			phase = api.PhaseTerminated
		}
		if _, err := x.report(phase, msg, 0); err != nil {
			return ctrl.Result{}, err
		}
		return x.edit(clearRun)
	}
	if r.Snapshot {
		if err := ensureAccess(x.ctx, x.Client, s); err != nil {
			return ctrl.Result{}, err
		}
	}
	if p.UID != r.PodUID {
		return x.report(api.PhaseFailed, "retiring pod UID changed unexpectedly", time.Minute)
	}
	if r.ID == "" && p.DeletionTimestamp == nil {
		// Upgrade an in-flight legacy drain while the original volume is still available.
		return x.beginRetirement(r.Drift)
	}
	// A pod without a node binding has no players and no agent that could acknowledge a drain.
	unstarted := x.neverStarted()
	if hasProofFinalizer(p) && (!r.Snapshot || !unstarted) {
		// The scheduler bound the pod before the fenced delete. Continue on the receipt path.
		return ctrl.Result{RequeueAfter: time.Millisecond}, releaseProofFinalizer(x.ctx, x.Client, p)
	}
	if r.Drift && s.Annotations[api.AnnotationSaveRequest] == "" && p.DeletionTimestamp == nil && !x.mayReplace() && s.Spec.Lifecycle.DesiredState != api.DesiredHibernated && s.Spec.Lifecycle.DesiredState != api.DesiredTerminated {
		return x.edit(clearDrain)
	}
	if d := r.DeleteAfter.Sub(x.now); d > 0 && p.DeletionTimestamp == nil {
		return x.report(api.PhaseDraining, "agent asked to drain", d)
	}
	requiresEmpty := s.Annotations[fleetScaleDown] == "true" || x.policyRequiresEmpty() || (r.Drift && s.Annotations[api.AnnotationForceUpdate] != "true")
	if requiresEmpty && !unstarted && p.DeletionTimestamp == nil && s.Annotations[api.AnnotationSaveRequest] == "" && (r.ID == "" || s.Annotations[api.AnnotationDrainAck] != r.ID || !x.empty()) {
		return x.report(api.PhaseDraining, "waiting for Paper to close admission and report zero players", drainInterval)
	}
	phase := api.PhaseStopping
	if r.Snapshot {
		if unstarted {
			return x.retireUnscheduled(r)
		}
		if s.Annotations[api.AnnotationSaveRequest] != r.ID {
			return x.edit(func(s *api.MinecraftServer) { s.Annotations[api.AnnotationSaveRequest] = r.ID })
		}
		if err := x.confirmSave(r); err != nil {
			return x.report(api.PhaseHibernating, "retaining pod until save verified: "+err.Error(), r.retryAfter(x.now, drainInterval))
		}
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

// retryAfter backs off receipt polling while storage is unavailable or the agent is
// still uploading. The delay doubles from initial up to one minute. It derives from the
// persisted drain deadline, so a new leader continues the same schedule. An agent
// annotation update still triggers an immediate reconcile.
func (r retirement) retryAfter(now time.Time, initial time.Duration) time.Duration {
	delay := initial
	for waited := now.Sub(r.DeleteAfter); waited >= delay && delay < time.Minute; {
		waited -= delay
		delay = min(2*delay, time.Minute)
	}
	return delay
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
	for _, k := range []string{api.AnnotationDrainRequested, api.AnnotationPlayers, api.AnnotationAgentState, api.AnnotationGameState, api.AnnotationShutdownRequested} {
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
	if waiting, res, err := x.awaitCredentials(p); waiting || err != nil {
		return res, err
	}
	// Clear per-run clocks before creating a new pod. Never reuse idle time from the sleeping run.
	x.status.ReadyTime = nil
	x.status.StartedTime = nil
	if _, err := x.report(api.PhasePending, "creating runtime pod", 0); err != nil {
		return ctrl.Result{}, err
	}
	if isSnapshot(p) && (s.Status.LastSnapshot != nil || s.Annotations[workload.OfficialRecoveryAnnotation] == "true") {
		// Pin the fact that this is an existing world even across a container restart.
		p.Spec.Containers[0].Env = append(p.Spec.Containers[0].Env, core.EnvVar{Name: "NEXUS_REQUIRE_SNAPSHOT", Value: "true"})
	}
	if err := x.Create(x.ctx, p); err != nil {
		return ctrl.Result{}, err
	}
	return ctrl.Result{}, x.pinAdmitted(p)
}

func (x *serverRun) pinAdmitted(p *core.Pod) error {
	base := p.DeepCopy()
	if p.Annotations == nil {
		p.Annotations = map[string]string{}
	}
	p.Annotations[admittedHash] = liveHash(p)
	return x.Patch(x.ctx, p, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{}))
}

func (x *serverRun) failedPod(reason string) (ctrl.Result, error) {
	s := x.server
	if isSnapshot(x.pod) {
		return x.report(api.PhaseFailed, reason+": retaining world volume for recovery", 30*time.Second)
	}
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
