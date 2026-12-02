package autoscaler

import (
	"context"
	"errors"
	"fmt"
	"reflect"
	"slices"
	"sort"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/tools/events"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/builder"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/controller"
	"sigs.k8s.io/controller-runtime/pkg/handler"
	"sigs.k8s.io/controller-runtime/pkg/predicate"
	"sigs.k8s.io/controller-runtime/pkg/reconcile"
)

// Options sets the budget and lifecycle limits shared by all burst pools.
type Options struct {
	Namespace                     string
	MaxNodes                      int
	MaxHourlyMilliUSD             int64
	Cooldown, Poll, OrphanTimeout time.Duration
	DryRun                        bool
}
type reconciler struct {
	Options
	client.Client
	reader   client.Reader
	recorder events.EventRecorder
	provider func(*api.NodePool, string, string) (Provider, error)
}

// Setup registers a serialized global controller. Every event maps to the same budget.
func Setup(m ctrl.Manager, o Options) error {
	if o.Namespace == "" || o.MaxNodes < 0 || o.MaxHourlyMilliUSD < 0 || o.Cooldown < 0 || o.Poll <= 0 ||
		o.OrphanTimeout <= o.Poll {
		return errors.New("invalid namespace, limits or intervals")
	}
	r := &reconciler{o, m.GetClient(), m.GetAPIReader(), m.GetEventRecorder("nexus-autoscaler"), cloudProvider}
	enqueue := handler.EnqueueRequestsFromMapFunc(func(context.Context, client.Object) []reconcile.Request {
		return []reconcile.Request{{NamespacedName: types.NamespacedName{Name: "budget"}}}
	})
	return ctrl.NewControllerManagedBy(m).
		Named("burst").
		WithOptions(controller.Options{MaxConcurrentReconciles: 1}).
		Watches(&api.NodePool{}, enqueue, builder.WithPredicates(predicate.GenerationChangedPredicate{})).
		Watches(&core.Pod{}, enqueue, builder.WithPredicates(predicate.NewPredicateFuncs(func(o client.Object) bool { return pending(o.(*core.Pod)) }))).
		Watches(&core.Node{}, enqueue, builder.WithPredicates(predicate.NewPredicateFuncs(func(o client.Object) bool { return o.GetLabels()[api.LabelNodeGroup] != "" }))).
		Complete(r)
}

func (r *reconciler) secret(ctx context.Context, name string) (map[string][]byte, error) {
	if name == "" {
		return nil, errors.New("secret reference is required")
	}
	var s core.Secret
	err := r.reader.Get(ctx, client.ObjectKey{Namespace: r.Namespace, Name: name}, &s)
	return s.Data, err
}

func (r *reconciler) view(ctx context.Context, p *api.NodePool) (*poolView, error) {
	v := &poolView{pool: p, status: *p.Status.DeepCopy(), inventory: map[string]Instance{}}
	if err := validatePool(p); err != nil {
		return v, err
	}
	if p.Spec.Provider == api.ProviderStatic {
		v.provider = staticProvider{r.reader, p.Name}
	} else {
		cred, err := r.secret(ctx, p.Spec.CredentialsSecretRef.Name)
		if err != nil {
			return v, err
		}
		v.provider, err = r.provider(p, string(cred["apiToken"]), string(cred["firewallID"]))
		if err != nil {
			return v, err
		}
	}
	instances, err := v.provider.List(ctx)
	if err != nil {
		return v, err
	}
	for _, i := range instances {
		if _, ok := v.inventory[i.Name]; ok || i.ID == "" || i.Name == "" {
			return v, errors.New("ambiguous instance identity")
		}
		v.inventory[i.Name] = i
	}
	return v, nil
}

func (r *reconciler) save(ctx context.Context, v *poolView) error {
	if r.DryRun {
		return nil
	}
	sort.Slice(v.status.Nodes, func(i, j int) bool { return v.status.Nodes[i].Name < v.status.Nodes[j].Name })
	v.status.ReadyNodes = 0
	for _, s := range v.status.Nodes {
		if s.State == "ready" {
			v.status.ReadyNodes++
		}
	}
	v.status.ObservedGeneration = v.pool.Generation
	if reflect.DeepEqual(v.pool.Status, v.status) {
		return nil
	}
	obj := v.pool.DeepCopy()
	obj.Status = *v.status.DeepCopy()
	if err := r.Status().Update(ctx, obj); err != nil {
		return err
	}
	v.pool = obj
	return nil
}

func (r *reconciler) condition(v *poolView, err error) {
	c := metav1.Condition{
		Type:               "Reconciled",
		Status:             metav1.ConditionTrue,
		Reason:             "InventoryReconciled",
		Message:            "Provider inventory reconciled",
		ObservedGeneration: v.pool.Generation,
	}
	if err != nil {
		c.Status = metav1.ConditionFalse
		c.Reason = "ReconcileFailed"
		c.Message = err.Error()
		old := meta.FindStatusCondition(v.status.Conditions, c.Type)
		if old == nil || old.Message != c.Message {
			r.event(v, "Warning", c.Reason, c.Message)
		}
	}
	meta.SetStatusCondition(&v.status.Conditions, c)
}

func (r *reconciler) event(v *poolView, kind, reason, msg string) {
	if !r.DryRun && r.recorder != nil {
		r.recorder.Eventf(v.pool, nil, kind, reason, "Scale", "%s", msg)
	}
}

func (r *reconciler) Reconcile(ctx context.Context, _ ctrl.Request) (ctrl.Result, error) {
	var pools api.NodePoolList
	var pods core.PodList
	var nodes core.NodeList
	if err := r.reader.List(ctx, &pools); err != nil {
		return ctrl.Result{}, err
	}
	if err := r.reader.List(ctx, &nodes); err != nil {
		return ctrl.Result{}, err
	}
	if err := r.reader.List(ctx, &pods); err != nil {
		return ctrl.Result{}, err
	}
	byName := map[string]*core.Node{}
	occupied := map[string]bool{}
	for i := range nodes.Items {
		n := &nodes.Items[i]
		byName[n.Name] = n
		occupied[n.Name] = true
	}
	now := time.Now().UTC()
	var views, observed []*poolView
	var errs []error
	for i := range pools.Items {
		p := &pools.Items[i]
		const finalizer = "nexus.jcedeno.us/burst-inventory"
		if !r.DryRun && p.Spec.Provider != api.ProviderStatic && p.DeletionTimestamp == nil &&
			!slices.Contains(p.Finalizers, finalizer) {
			base := p.DeepCopy()
			p.Finalizers = append(p.Finalizers, finalizer)
			if err := r.Patch(ctx, p, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})); err != nil {
				return ctrl.Result{}, err
			}
		}
		v, err := r.view(ctx, p)
		observed = append(observed, v)
		if err == nil {
			err = r.observe(ctx, v, byName, pods.Items, now)
		}
		r.condition(v, err)
		if e := r.save(ctx, v); e != nil {
			return ctrl.Result{}, e
		}
		if err != nil {
			errs = append(errs, fmt.Errorf("pool %s: %w", v.pool.Name, err))
			continue
		}
		if !r.DryRun && v.pool.DeletionTimestamp != nil && len(v.status.Nodes) == 0 &&
			slices.Contains(v.pool.Finalizers, finalizer) {
			base := v.pool.DeepCopy()
			v.pool.Finalizers = slices.DeleteFunc(v.pool.Finalizers, func(s string) bool { return s == finalizer })
			if err := r.Patch(ctx, v.pool, client.MergeFromWithOptions(base, client.MergeFromWithOptimisticLock{})); err != nil {
				return ctrl.Result{}, err
			}
			continue
		}
		for _, s := range v.status.Nodes {
			occupied[s.Name] = true
		}
		views = append(views, v)
	}
	if len(errs) == 0 {
		alloc := plan(
			views,
			nodes.Items,
			pods.Items,
			limits{r.MaxNodes, r.MaxHourlyMilliUSD, r.Cooldown, r.OrphanTimeout},
			now,
		)
		for _, v := range views {
			for j := 0; j < alloc[v.pool.Name]; j++ {
				if err := r.provision(ctx, v, occupied, now); err != nil {
					r.condition(v, err)
					errs = append(errs, err, r.save(ctx, v))
					break
				}
			}
		}
	}
	publish(observed, r.MaxHourlyMilliUSD)
	return ctrl.Result{RequeueAfter: r.Poll}, errors.Join(errs...)
}

func (r *reconciler) provision(ctx context.Context, v *poolView, occupied map[string]bool, now time.Time) error {
	secret, err := r.secret(ctx, v.pool.Spec.Bootstrap.TokenSecretRef.Name)
	if err != nil {
		return err
	}
	name, err := nextName(v.pool, secret, occupied)
	if err != nil {
		return err
	}
	data, err := renderBootstrap(v.pool, name, secret)
	if err != nil {
		return err
	}
	occupied[name] = true
	if r.DryRun {
		ctrl.LoggerFrom(ctx).Info("would provision", "pool", v.pool.Name, "node", name)
		return nil
	}
	// Reserve budget before the external side effect. An ambiguous POST is reconciled
	// by inventory (or expires after the join deadline), never immediately replayed.
	v.status.Nodes = append(
		v.status.Nodes,
		api.PoolNode{Name: name, State: "provisioning", CreatedAt: metav1.NewTime(now)},
	)
	if err = r.save(ctx, v); err != nil {
		return err
	}
	i, err := v.provider.Create(ctx, name, data)
	if err != nil {
		return err
	}
	for j := range v.status.Nodes {
		if s := &v.status.Nodes[j]; s.Name == name {
			s.ProviderID = i.ID
			s.PublicIP = i.IP
			s.State = "joining"
			break
		}
	}
	r.event(v, "Normal", "InstanceCreated", "Waiting for "+name+" to join")
	return r.save(ctx, v)
}
