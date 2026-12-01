package autoscaler

import (
	"context"
	"errors"
	"fmt"
	"sort"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	policy "k8s.io/api/policy/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const cordonOwner = "nexus.jcedeno.us/cordoned-by-pool"

func daemon(p *core.Pod) bool {
	o := metav1.GetControllerOf(p)
	return o != nil && o.Kind == "DaemonSet" && o.APIVersion == "apps/v1"
}

func hostsGame(pods []core.Pod, name string) bool {
	for i := range pods {
		p := &pods[i]
		if p.Spec.NodeName == name && active(p) && !daemon(p) && p.Labels[api.LabelServerID] != "" {
			return true
		}
	}
	return false
}

func owned(p *api.NodePool, n *core.Node) bool {
	return n.Labels[api.LabelNodePool] == "burst" && n.Labels[api.LabelNodeGroup] == p.Name
}

func longNotReady(n *core.Node, now time.Time, timeout time.Duration) bool {
	for _, c := range n.Status.Conditions {
		if c.Type == core.NodeReady {
			return c.Status != core.ConditionTrue && !c.LastTransitionTime.IsZero() &&
				now.Sub(c.LastTransitionTime.Time) >= timeout
		}
	}
	return !n.CreationTimestamp.IsZero() && now.Sub(n.CreationTimestamp.Time) >= timeout
}

func (r *reconciler) observe(
	ctx context.Context,
	v *poolView,
	nodes map[string]*core.Node,
	pods []core.Pod,
	now time.Time,
) error {
	records := map[string]api.PoolNode{}
	static := v.pool.Spec.Provider == api.ProviderStatic
	if !static {
		for _, s := range v.status.Nodes {
			records[s.Name] = s
		}
	}
	for name, i := range v.inventory {
		s := records[name]
		if s.ProviderID != "" && s.ProviderID != i.ID {
			return errors.New("provider ID changed for " + name)
		}
		s.Name = name
		s.ProviderID = i.ID
		s.PublicIP = i.IP
		if s.CreatedAt.IsZero() {
			s.CreatedAt = metav1.NewTime(i.Created)
			if s.CreatedAt.IsZero() {
				s.CreatedAt = metav1.NewTime(now)
			}
		}
		records[name] = s
	}
	var names []string
	for name := range records {
		names = append(names, name)
	}
	sort.Strings(names)
	// Process in-progress drains first so the same slots are reserved across restarts.
	sort.SliceStable(
		names,
		func(i, j int) bool { return retiring(records[names[i]]) && !retiring(records[names[j]]) },
	)
	excess := len(v.inventory) - int(v.pool.Spec.MinNodes)
	var next []api.PoolNode
	var errs []error
	for _, name := range names {
		s := records[name]
		n := nodes[name]
		if static {
			s.State = "joining"
			if n != nil && ready(n) {
				s.State = "ready"
			}
			next = append(next, s)
			continue
		}
		remove, err := r.advance(ctx, v, &s, n, pods, now, excess > 0)
		if err != nil {
			errs = append(errs, err)
		}
		if _, real := v.inventory[name]; real && (remove || retiring(s)) {
			excess--
		}
		if !remove {
			next = append(next, s)
		}
	}
	v.status.Nodes = next
	return errors.Join(errs...)
}

func retiring(s api.PoolNode) bool { return s.State == "deleting" || s.State == "draining" }

func (r *reconciler) advance(
	ctx context.Context,
	v *poolView,
	s *api.PoolNode,
	n *core.Node,
	pods []core.Pod,
	now time.Time,
	excess bool,
) (bool, error) {
	_, hasVM := v.inventory[s.Name]
	expired := now.Sub(s.CreatedAt.Time) >= r.OrphanTimeout
	if n != nil && !owned(v.pool, n) {
		return false, fmt.Errorf("node %s has conflicting ownership labels", s.Name)
	}
	if !hasVM {
		if s.ProviderID == "" {
			return n == nil && expired, nil
		}
		// A filtered list omission may indicate a retag, an API lag, or a lost VM.
		i, err := v.provider.Get(ctx, s.ProviderID)
		if err == nil {
			return false, fmt.Errorf("inventory omitted existing instance %s", i.ID)
		}
		if !errors.Is(err, ErrMissing) {
			return false, err
		}
		if n == nil {
			return true, nil
		}
		s.State = "joining"
		if longNotReady(n, now, r.OrphanTimeout) {
			return false, r.retire(ctx, v, s, n, true)
		}
		return false, nil
	}
	if n == nil {
		if s.State == "ready" {
			t := metav1.NewTime(now)
			s.EmptySince = &t
		}
		if s.EmptySince != nil {
			expired = now.Sub(s.EmptySince.Time) >= r.OrphanTimeout
		}
		if hostsGame(pods, s.Name) {
			return false, nil
		}
		if !retiring(*s) {
			s.State = "joining"
		}
		if excess && (expired || retiring(*s)) {
			s.State = "deleting"
			return false, r.retire(ctx, v, s, nil, false)
		}
		return false, nil
	}
	if retiring(*s) {
		if !excess && n.Annotations[cordonOwner] == string(v.pool.UID) {
			if !r.DryRun {
				obj := n.DeepCopy()
				obj.Spec.Unschedulable = false
				delete(obj.Annotations, cordonOwner)
				if err := r.Update(ctx, obj); err != nil {
					return false, err
				}
			}
			s.State = "ready"
			s.EmptySince = nil
			return false, nil
		}
		if excess {
			return false, r.retire(ctx, v, s, n, false)
		}
		return false, nil
	}
	if !ready(n) {
		s.State = "joining"
		s.EmptySince = nil
		return false, nil
	}
	if s.State != "ready" && !r.DryRun {
		latency.WithLabelValues(v.pool.Name).Observe(now.Sub(s.CreatedAt.Time).Seconds())
	}
	s.State = "ready"
	if hostsGame(pods, s.Name) {
		s.EmptySince = nil
		return false, nil
	}
	if s.EmptySince == nil {
		t := metav1.NewTime(now)
		s.EmptySince = &t
	}
	if !excess || now.Sub(s.EmptySince.Time) < time.Duration(v.pool.Spec.ScaleDownAfterSeconds)*time.Second {
		return false, nil
	}
	// Persist the drain decision before the first cordon. A restart resumes here.
	s.State = "draining"
	r.event(v, "Normal", "DrainStarted", "Idle node "+s.Name)
	return false, nil
}

// retire rechecks labels, VM identity and current pods immediately before each
// destructive step. Eviction admission enforces disruption budgets.
func (r *reconciler) retire(
	ctx context.Context,
	v *poolView,
	s *api.PoolNode,
	snapshot *core.Node,
	vmMissing bool,
) error {
	if r.DryRun {
		ctrl.LoggerFrom(ctx).Info("would retire", "pool", v.pool.Name, "node", s.Name)
		return nil
	}
	var n core.Node
	err := r.reader.Get(ctx, client.ObjectKey{Name: s.Name}, &n)
	if apierrors.IsNotFound(err) {
		if vmMissing {
			return nil
		}
		return r.deleteVM(ctx, v, s)
	}
	if err != nil {
		return err
	}
	if snapshot == nil || snapshot.UID != n.UID || !owned(v.pool, &n) {
		return errors.New("node identity changed before retirement")
	}
	if vmMissing {
		// There is no host left on which an evicted pod could terminate.
		// Recheck the transition on the fresh Node before removing its stale API record.
		if !longNotReady(&n, time.Now(), r.OrphanTimeout) {
			return nil
		}
		s.State = "deleting"
		return client.IgnoreNotFound(
			r.Delete(ctx, &n, client.Preconditions{UID: &n.UID, ResourceVersion: &n.ResourceVersion}),
		)
	}
	i, err := v.provider.Get(ctx, s.ProviderID)
	if err != nil {
		return err
	}
	if i.Name != n.Name {
		return errOwnership
	}
	if !n.Spec.Unschedulable {
		if n.Annotations == nil {
			n.Annotations = map[string]string{}
		}
		n.Annotations[cordonOwner] = string(v.pool.UID)
		n.Spec.Unschedulable = true
		return r.Update(ctx, &n)
	}
	var list core.PodList
	if err = r.reader.List(ctx, &list, client.MatchingFields{"spec.nodeName": n.Name}); err != nil {
		return err
	}
	if hostsGame(list.Items, n.Name) {
		return nil
	}
	remaining := false
	for j := range list.Items {
		p := &list.Items[j]
		if !active(p) || daemon(p) {
			continue
		}
		remaining = true
		if p.DeletionTimestamp != nil || p.Annotations[core.MirrorPodAnnotationKey] != "" {
			continue
		}
		ev := &policy.Eviction{
			ObjectMeta:    metav1.ObjectMeta{Name: p.Name, Namespace: p.Namespace},
			DeleteOptions: &metav1.DeleteOptions{Preconditions: &metav1.Preconditions{UID: &p.UID}},
		}
		if err := r.SubResource("eviction").Create(ctx, p, ev); err != nil && !apierrors.IsTooManyRequests(err) &&
			!apierrors.IsNotFound(err) {
			return err
		}
	}
	if remaining {
		return nil
	}
	s.State = "deleting"
	if err := r.Delete(ctx, &n, client.Preconditions{UID: &n.UID, ResourceVersion: &n.ResourceVersion}); err != nil &&
		!apierrors.IsNotFound(err) {
		return err
	}
	// Do not leave a polling interval for a running kubelet to re-register.
	err = r.reader.Get(ctx, client.ObjectKey{Name: s.Name}, &core.Node{})
	if apierrors.IsNotFound(err) {
		return r.deleteVM(ctx, v, s)
	}
	return err
}

func (r *reconciler) deleteVM(ctx context.Context, v *poolView, s *api.PoolNode) error {
	i, err := v.provider.Get(ctx, s.ProviderID)
	if errors.Is(err, ErrMissing) {
		return nil
	}
	if err != nil {
		return err
	}
	if i.Name != s.Name {
		return errOwnership
	}
	s.State = "deleting"
	if err = v.provider.Delete(ctx, i.ID); err == nil {
		r.event(v, "Normal", "InstanceDeleted", s.Name)
	}
	return err
}
