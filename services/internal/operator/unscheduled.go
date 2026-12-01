package operator

import (
	"context"
	"encoding/json"
	"slices"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	// ConditionRetirementConfirmed is the MinecraftServer status condition that tells
	// consumers the runtime no longer consumes compute.
	//
	// It is True only when an uncached read found no runtime pod for the server and
	// the phase is Hibernated or Terminated. For Snapshot servers that also means the
	// world is settled: either the final receipt of the retired pod was verified, or
	// the pod was proven never to have been bound to a node. Consumers must compare
	// the condition's observedGeneration with metadata.generation. The operator writes
	// False for the new generation before it creates another pod.
	ConditionRetirementConfirmed = "RetirementConfirmed"

	// proofFinalizer holds a never-bound pod's API object across its deletion.
	proofFinalizer = domain + "unscheduled-retirement"
)

// neverStarted reports whether the pod provably never ran a container. The proof is
// the missing node binding: a container needs a kubelet, a kubelet needs the binding,
// and the binding is immutable once written. The remaining fields are corroboration,
// so an unexpected status keeps the pod on the receipt path.
func (x *serverRun) neverStarted() bool {
	p := x.pod
	_, agentReported := x.server.Annotations[api.AnnotationAgentState]
	return p.UID != "" && p.ResourceVersion != "" && p.Spec.NodeName == "" &&
		!agentReported && !podCondition(p, core.PodScheduled) && !podCondition(p, core.PodReady) &&
		(p.Status.Phase == "" || p.Status.Phase == core.PodPending) && p.Status.StartTime == nil &&
		p.Status.PodIP == "" && p.Status.HostIP == "" &&
		len(p.Status.ContainerStatuses) == 0 && len(p.Status.InitContainerStatuses) == 0 &&
		len(p.Status.EphemeralContainerStatuses) == 0
}

func hasProofFinalizer(p *core.Pod) bool {
	return slices.Contains(p.Finalizers, proofFinalizer)
}

func releaseProofFinalizer(ctx context.Context, c client.Client, p *core.Pod) error {
	base := p.DeepCopy()
	p.Finalizers = slices.DeleteFunc(p.Finalizers, func(f string) bool { return f == proofFinalizer })
	return client.IgnoreNotFound(c.Patch(ctx, p, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})))
}

// retireUnscheduled removes a never-bound Snapshot pod without a final receipt. Such a
// pod has no agent to write one and no volume that could hold world changes, so the
// previously committed snapshot stays current.
//
// Each reconcile performs one fenced step:
//
//  1. Add proofFinalizer under an optimistic lock.
//  2. Delete with UID and resourceVersion preconditions. A scheduler binding in
//     between changes the resourceVersion, fails the delete and returns the pod to
//     the receipt path. The API server rejects bindings for deleting pods, so a
//     successful delete makes the unbound state permanent.
//  3. Record NeverStarted in the retirement record while the finalizer still holds the
//     object. A new leader can therefore tell this fenced delete from a pod that ran
//     and then vanished.
//  4. Release the finalizer. The pod disappears and finishRetirement completes.
func (x *serverRun) retireUnscheduled(r retirement) (ctrl.Result, error) {
	p := x.pod
	next := ctrl.Result{RequeueAfter: time.Millisecond}
	switch {
	case p.DeletionTimestamp == nil && !hasProofFinalizer(p):
		base := p.DeepCopy()
		p.Finalizers = append(p.Finalizers, proofFinalizer)
		return next, ignoreLostRace(x.Patch(x.ctx, p, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})))
	case p.DeletionTimestamp == nil:
		return next, ignoreLostRace(x.removePod())
	case !r.NeverStarted:
		r.NeverStarted = true
		record, _ := json.Marshal(r)
		if x.Events != nil {
			x.Events.Eventf(x.server, nil, core.EventTypeNormal, "NeverStartedPodRetired", "Retire", "pod %s was never bound to a node; retiring it without a final save", p.Name)
		}
		return x.edit(func(s *api.MinecraftServer) { s.Annotations[retirementKey] = string(record) })
	case hasProofFinalizer(p):
		return next, releaseProofFinalizer(x.ctx, x.Client, p)
	}
	return x.report(api.PhaseStopping, "waiting for never-started pod removal", drainInterval)
}

// ignoreLostRace treats a failed precondition as a prompt to observe the pod again.
func ignoreLostRace(err error) error {
	if kerrors.IsConflict(err) {
		return nil
	}
	return client.IgnoreNotFound(err)
}
