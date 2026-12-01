package operator

import (
	"cmp"
	"context"
	"fmt"
	"slices"
	"strconv"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/util/rand"
	"k8s.io/apimachinery/pkg/util/validation"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/recorder"
)

// FleetReconciler keeps warm capacity and drains eligible surplus members.
type FleetReconciler struct {
	client.Client
	Reader client.Reader
	Events recorder.EventRecorder
	Now    func() time.Time
}
type fleetPlan struct {
	status api.ServerFleetStatus
	create int32
	remove []*api.MinecraftServer
}

func memberState(s *api.MinecraftServer) (int32, string) {
	n, g := s.Status.Players, s.Status.GameState
	if count, err := strconv.ParseInt(s.Annotations[api.AnnotationPlayers], 10, 32); err == nil && count >= 0 {
		n = int32(count)
	}
	if state := s.Annotations[api.AnnotationGameState]; state != "" {
		g = state
	}
	return n, g
}
func joinable(s *api.MinecraftServer, f *api.ServerFleet, players int32, state string) bool {
	if s.Status.Phase != api.PhaseReady || s.Annotations[api.AnnotationDrainRequested] == "true" || s.Annotations[api.AnnotationShutdownRequested] == "true" {
		return false
	}
	capacity := cmp.Or(s.Spec.MaxPlayers, int32(20))
	switch s.Spec.Kind {
	case api.KindLobby, api.KindLimbo:
		if f.Spec.SoftCapacity > 0 {
			capacity = min(capacity, f.Spec.SoftCapacity)
		}
		return players < capacity && state != "IN_GAME" && state != "ENDING"
	default:
		return players < capacity && (state == "WAITING" || state == "STARTING")
	}
}

func planFleet(f *api.ServerFleet, members []api.MinecraftServer, demand int32) fleetPlan {
	p := fleetPlan{status: api.ServerFleetStatus{ObservedGeneration: f.Generation, Conditions: slices.Clone(f.Status.Conditions)}}
	var starting, active int32
	for i := range members {
		s := &members[i]
		if !metav1.IsControlledBy(s, f) || s.Status.Phase == api.PhaseTerminated || s.Status.Phase == api.PhaseHibernated {
			continue
		}
		p.status.Replicas++
		n, state := memberState(s)
		p.status.Players += n
		if state == "IN_GAME" {
			p.status.InGameReplicas++
		}
		if s.DeletionTimestamp != nil || s.Spec.Lifecycle.DesiredState == api.DesiredTerminated || s.Spec.Lifecycle.DesiredState == api.DesiredHibernated || s.Annotations[api.AnnotationShutdownRequested] == "true" {
			continue
		}
		active++
		if s.Status.Phase == api.PhaseReady {
			p.status.ReadyReplicas++
		}
		switch s.Status.Phase {
		case "", api.PhasePending, api.PhaseStarting, api.PhaseRestoring:
			starting++
		}
		if joinable(s, f, n, state) {
			p.status.JoinableReplicas++
			if n == 0 && s.Status.Players == 0 && !activeMatch(state) && !activeMatch(s.Status.GameState) {
				p.remove = append(p.remove, s)
			}
		}
	}
	target := int32(min(int64(f.Spec.MaxReplicas), int64(f.Spec.Buffer)+int64(demand)))
	need := max(f.Spec.MinReplicas-active, target-p.status.JoinableReplicas-starting)
	p.create = max(0, min(need, f.Spec.MaxReplicas-p.status.Replicas))
	surplus := max(active-f.Spec.MaxReplicas, p.status.JoinableReplicas-target)
	count := max(0, min(int32(len(p.remove)), surplus, active-f.Spec.MinReplicas))
	// Prefer to keep older warm servers. Break timestamp ties for deterministic reconciliation.
	slices.SortFunc(p.remove, func(a, b *api.MinecraftServer) int {
		if d := b.CreationTimestamp.Compare(a.CreationTimestamp.Time); d != 0 {
			return d
		}
		return cmp.Compare(a.Name, b.Name)
	})
	p.remove = p.remove[:count]
	return p
}

// Reconcile aggregates live members, maintains warm capacity and requests delayed scale-down.
func (r *FleetReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	reader := r.Reader
	if reader == nil {
		reader = r.Client
	}
	f := &api.ServerFleet{}
	if err := reader.Get(ctx, req.NamespacedName, f); err != nil {
		return ctrl.Result{}, client.IgnoreNotFound(err)
	}
	if f.DeletionTimestamp != nil {
		return ctrl.Result{}, nil
	}
	var members api.MinecraftServerList
	if err := reader.List(ctx, &members, client.InNamespace(f.Namespace), client.MatchingLabels{api.LabelFleet: f.Name}); err != nil {
		return ctrl.Result{}, err
	}
	now := time.Now()
	if r.Now != nil {
		now = r.Now()
	}
	var demand int64
	var err error
	if raw := f.Annotations[api.AnnotationFleetDemand]; raw != "" {
		demand, err = strconv.ParseInt(raw, 10, 32)
	}
	p := planFleet(f, members.Items, int32(max(0, demand)))
	t := &api.ServerTemplate{}
	var invalid error
	switch {
	case err != nil || demand < 0:
		invalid = fmt.Errorf("fleet demand must be a nonnegative integer")
	case f.Spec.MinReplicas > f.Spec.MaxReplicas || f.Spec.Buffer < 0 || f.Spec.SoftCapacity < 0 || f.Spec.ScaleDownDelaySeconds < 0:
		invalid = fmt.Errorf("invalid fleet bounds, buffer, capacity or delay")
	case len(f.Name) > 57 || len(validation.IsDNS1123Label(f.Name)) != 0:
		invalid = fmt.Errorf("fleet name must be a DNS label at most 57 characters long")
	default:
		if err := reader.Get(ctx, client.ObjectKey{Namespace: f.Namespace, Name: f.Spec.TemplateRef}, t); err != nil {
			invalid = err
		} else {
			invalid = validateTemplate(t)
			if invalid == nil && (t.Spec.Kind == api.KindPersistent || t.Spec.Persistence.Mode == api.PersistenceSnapshot) {
				invalid = fmt.Errorf("fleet members must be ephemeral; template %s is persistent", t.Name)
			}
		}
	}
	msg := "fleet configuration accepted"
	if invalid != nil {
		msg = invalid.Error()
	}
	setCondition(&p.status.Conditions, "Valid", invalid == nil, "Configuration", msg, f.Generation, now)
	surplus := len(p.remove) > 0 && invalid == nil
	setCondition(&p.status.Conditions, "Surplus", surplus, "Capacity", "continuous surplus eligible for scale-down", f.Generation, now)
	if !equality.Semantic.DeepEqual(f.Status, p.status) {
		if invalid != nil && r.Events != nil {
			r.Events.Eventf(f, nil, core.EventTypeWarning, "InvalidFleet", "Validate", "%s", msg)
		}
		f.Status = p.status
		if err := r.Status().Update(ctx, f); err != nil {
			return ctrl.Result{}, err
		}
	}
	if invalid != nil {
		return ctrl.Result{RequeueAfter: 30 * time.Second}, nil
	}
	if p.create > 0 {
		// Bound work per turn and observe successful creates before retrying a partial batch.
		for range min(p.create, 8) {
			if err := r.Create(ctx, newMember(f, t)); err != nil {
				return ctrl.Result{}, err
			}
		}
		return ctrl.Result{RequeueAfter: time.Millisecond}, nil
	}
	if surplus {
		since := meta.FindStatusCondition(p.status.Conditions, "Surplus").LastTransitionTime
		delay := time.Duration(f.Spec.ScaleDownDelaySeconds) * time.Second
		if d := since.Add(delay).Sub(now); d > 0 {
			return ctrl.Result{RequeueAfter: d}, nil
		}
		// Each optimistic patch requires the status and agent annotations seen in the plan to still match.
		for _, s := range p.remove[:min(len(p.remove), 8)] {
			base := s.DeepCopy()
			s.Spec.Lifecycle.DesiredState = api.DesiredTerminated
			if s.Annotations == nil {
				s.Annotations = map[string]string{}
			}
			s.Annotations[fleetScaleDown] = "true"
			s.Annotations[api.AnnotationDrainRequested] = "true"
			if err := r.Patch(ctx, s, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})); err != nil {
				return ctrl.Result{}, err
			}
		}
		return ctrl.Result{RequeueAfter: time.Millisecond}, nil
	}
	return ctrl.Result{}, nil
}

func newMember(f *api.ServerFleet, t *api.ServerTemplate) *api.MinecraftServer {
	name := f.Name + "-" + rand.String(5)
	s := &api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: f.Namespace, OwnerReferences: owner(f, "ServerFleet")}, Spec: api.MinecraftServerSpec{
		ServerID: name, TemplateRef: t.Name, Kind: t.Spec.Kind, GameType: t.Spec.GameType, Fleet: f.Name, MaxPlayers: cmp.Or(t.Spec.MaxPlayers, 20),
		Settings: f.Spec.Settings, Placement: f.Spec.Placement, Persistence: api.PersistenceSpec{Mode: api.PersistenceEphemeral}, Lifecycle: api.LifecycleSpec{DesiredState: api.DesiredRunning},
	}}
	s.Labels = labels(s.Spec)
	return s
}
