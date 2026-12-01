package autoscaler

import (
	"context"
	"errors"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	policy "k8s.io/api/policy/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	clientgoscheme "k8s.io/client-go/kubernetes/scheme"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/client/interceptor"
)

type memoryCloud struct {
	instances          map[string]Instance
	creates, deletes   int
	createErr, listErr error
}

func (p *memoryCloud) List(context.Context) ([]Instance, error) {
	var out []Instance
	for _, i := range p.instances {
		out = append(out, i)
	}
	return out, p.listErr
}

func (p *memoryCloud) Get(_ context.Context, id string) (Instance, error) {
	for _, i := range p.instances {
		if i.ID == id {
			return i, nil
		}
	}
	return Instance{}, ErrMissing
}

func (p *memoryCloud) Create(_ context.Context, name string, _ []byte) (Instance, error) {
	p.creates++
	i := Instance{ID: "vm-" + name, Name: name, Created: time.Now().UTC()}
	p.instances[name] = i
	return i, p.createErr
}

func (p *memoryCloud) Delete(ctx context.Context, id string) error {
	i, e := p.Get(ctx, id)
	if e != nil {
		return e
	}
	delete(p.instances, i.Name)
	p.deletes++
	return nil
}

func rig(
	t *testing.T,
	p *api.NodePool,
	cloud *memoryCloud,
	evict interceptor.Funcs,
	objs ...client.Object,
) *reconciler {
	t.Helper()
	scheme := runtime.NewScheme()
	if err := clientgoscheme.AddToScheme(scheme); err != nil {
		t.Fatal(err)
	}
	if err := api.AddToScheme(scheme); err != nil {
		t.Fatal(err)
	}
	p.Spec.CredentialsSecretRef.Name = "cloud"
	p.Spec.Bootstrap.TokenSecretRef.Name = "bootstrap"
	secret := func(name string, data map[string][]byte) *core.Secret {
		return &core.Secret{ObjectMeta: metav1.ObjectMeta{Namespace: "nexus", Name: name}, Data: data}
	}
	objs = append(
		objs,
		p,
		secret("cloud", map[string][]byte{"apiToken": []byte("test"), "firewallID": []byte("7")}),
		secret("bootstrap", map[string][]byte{"token": []byte("test"), "tailscaleAuthKey": []byte("test")}),
	)
	c := fake.NewClientBuilder().
		WithScheme(scheme).
		WithStatusSubresource(&api.NodePool{}, &core.Node{}).
		WithObjects(objs...).
		WithIndex(&core.Pod{}, "spec.nodeName", func(o client.Object) []string { return []string{o.(*core.Pod).Spec.NodeName} }).
		WithInterceptorFuncs(evict).
		Build()
	return &reconciler{
		Options: Options{
			Namespace:         "nexus",
			MaxNodes:          4,
			MaxHourlyMilliUSD: 200,
			OrphanTimeout:     time.Hour,
			Poll:              time.Second,
		},
		Client:   c,
		reader:   c,
		provider: func(*api.NodePool, string, string) (Provider, error) { return cloud, nil },
	}
}

func tick(t *testing.T, r *reconciler) {
	t.Helper()
	if _, err := r.Reconcile(context.Background(), ctrl.Request{}); err != nil {
		t.Fatal(err)
	}
}

func status(t *testing.T, r *reconciler, p *api.NodePool) api.NodePoolStatus {
	t.Helper()
	var out api.NodePool
	if err := r.Get(context.Background(), client.ObjectKeyFromObject(p), &out); err != nil {
		t.Fatal(err)
	}
	return out.Status
}

func TestLostCreateResponseAndDryRun(t *testing.T) {
	p := testPool("cheap", 10).pool
	pod := job()
	pod.Name = "one"
	pod.Namespace = "game"
	cloud := &memoryCloud{instances: map[string]Instance{}, createErr: errors.New("timeout after POST")}
	r := rig(t, p, cloud, interceptor.Funcs{}, &pod)
	r.DryRun = true
	tick(t, r)
	if cloud.creates != 0 || len(status(t, r, p).Nodes) != 0 {
		t.Fatal("dry run mutated state")
	}
	r.DryRun = false
	if _, err := r.Reconcile(context.Background(), ctrl.Request{}); err == nil {
		t.Fatal("expected create failure")
	}
	if s := status(t, r, p); len(s.Nodes) != 1 || s.Nodes[0].State != "provisioning" {
		t.Fatalf("missing reservation: %+v", s)
	}
	cloud.createErr = nil
	restarted := *r
	tick(t, &restarted)
	if s := status(t, r, p); cloud.creates != 1 || len(s.Nodes) != 1 || s.Nodes[0].State != "joining" ||
		s.Nodes[0].ProviderID == "" {
		t.Fatalf("failed to adopt: %+v", s)
	}
}

func TestDrainWaitsForPDBAndPodDisappearance(t *testing.T) {
	p := testPool("cheap", 10).pool
	n := templateNode(p, "cheap-abc")
	n.UID = "uidnode"
	n.Status.Conditions = []core.NodeCondition{{Type: core.NodeReady, Status: core.ConditionTrue}}
	now := metav1.Now()
	old := metav1.NewTime(now.Add(-time.Hour))
	p.Status.Nodes = []api.PoolNode{
		{Name: n.Name, State: "ready", ProviderID: "vm", CreatedAt: old, EmptySince: &old},
	}
	cloud := &memoryCloud{instances: map[string]Instance{n.Name: {ID: "vm", Name: n.Name, Created: old.Time}}}
	remaining := &core.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: "helper", Namespace: "game", UID: "helper"},
		Spec:       core.PodSpec{NodeName: n.Name},
	}
	counted := 0
	permit := false
	r := rig(
		t,
		p,
		cloud,
		interceptor.Funcs{
			SubResourceCreate: func(ctx context.Context, c client.Client, sub string, obj, body client.Object, _ ...client.SubResourceCreateOption) error {
				if sub != "eviction" || *body.(*policy.Eviction).DeleteOptions.Preconditions.UID != obj.GetUID() {
					t.Fatal("unprotected eviction")
				}
				counted++
				if !permit {
					return apierrors.NewTooManyRequests("PDB", 1)
				}
				return c.Delete(ctx, obj)
			},
		},
		n,
		remaining,
	)
	tick(t, r)
	tick(t, r)
	tick(t, r)
	if counted != 1 || cloud.deletes != 0 || status(t, r, p).Nodes[0].State != "draining" {
		t.Fatal("drain bypassed PDB")
	}
	permit = true
	tick(t, r)
	if cloud.deletes != 0 {
		t.Fatal("deleted before pod disappearance")
	}
	tick(t, r)
	if err := r.Get(context.Background(), client.ObjectKeyFromObject(n), &core.Node{}); !apierrors.IsNotFound(err) {
		t.Fatal("Node should be gone before VM")
	}
	tick(t, r)
	tick(t, r)
	if cloud.deletes != 1 || len(status(t, r, p).Nodes) != 0 {
		t.Fatal("drain did not finish")
	}
}

func TestOrphanAndMinimum(t *testing.T) {
	for _, tc := range []struct {
		name string
		age  time.Duration
		min  int32
		want int
	}{{"boot grace", time.Minute, 0, 0}, {"expired", 2 * time.Hour, 0, 1}, {"pool minimum", 2 * time.Hour, 1, 0}} {
		t.Run(tc.name, func(t *testing.T) {
			p := testPool("cheap", 10).pool
			p.Spec.MinNodes = tc.min
			i := Instance{ID: "vm", Name: "cheap-test", Created: time.Now().Add(-tc.age)}
			cloud := &memoryCloud{instances: map[string]Instance{i.Name: i}}
			r := rig(t, p, cloud, interceptor.Funcs{})
			tick(t, r)
			if cloud.deletes != tc.want {
				t.Fatalf("deleted %d", cloud.deletes)
			}
		})
	}
}

func TestMissingVMRequiresOldNotReadyAndOwnership(t *testing.T) {
	for _, tc := range []struct {
		name    string
		age     time.Duration
		label   string
		removed bool
	}{{"recent", time.Minute, "burst", false}, {"stale", 2 * time.Hour, "burst", true}, {"dedicated", 2 * time.Hour, "dedicated", false}, {"unlabelled", 2 * time.Hour, "", false}} {
		t.Run(tc.name, func(t *testing.T) {
			p := testPool("cheap", 10).pool
			n := templateNode(p, "cheap-one")
			n.Labels[api.LabelNodePool] = tc.label
			n.UID = "unique"
			old := metav1.NewTime(time.Now().Add(-tc.age))
			n.Status.Conditions = []core.NodeCondition{
				{Type: core.NodeReady, Status: core.ConditionUnknown, LastTransitionTime: old},
			}
			p.Status.Nodes = []api.PoolNode{{Name: n.Name, ProviderID: "gone", State: "ready", CreatedAt: old}}
			cloud := &memoryCloud{instances: map[string]Instance{}}
			r := rig(t, p, cloud, interceptor.Funcs{}, n)
			for range 2 {
				_, err := r.Reconcile(context.Background(), ctrl.Request{})
				if (err != nil) != (tc.label != "burst") {
					t.Fatal(err)
				}
			}
			err := r.Get(context.Background(), client.ObjectKeyFromObject(n), &core.Node{})
			if apierrors.IsNotFound(err) != tc.removed || cloud.deletes != 0 {
				t.Fatalf("removal: %v", err)
			}
		})
	}
}

func TestStaticPoolOnlyReportsDedicatedMembers(t *testing.T) {
	p := testPool("home", 10).pool
	p.Spec.Provider = api.ProviderStatic
	n := templateNode(p, "home-one")
	n.Labels[api.LabelNodePool] = "dedicated"
	n.Status.Conditions = []core.NodeCondition{{Type: core.NodeReady, Status: core.ConditionTrue}}
	other := n.DeepCopy()
	other.Name = "home-foreign"
	other.Labels[api.LabelNodeGroup] = "someone-else"
	cloud := &memoryCloud{}
	r := rig(t, p, cloud, interceptor.Funcs{}, n, other)
	tick(t, r)
	s := status(t, r, p)
	if len(s.Nodes) != 1 || s.Nodes[0].Name != n.Name || s.ReadyNodes != 1 || cloud.creates+cloud.deletes != 0 {
		t.Fatalf("static inventory: %+v", s)
	}
}

func TestGameAndDaemonIdleAccounting(t *testing.T) {
	now := time.Now()
	old := metav1.NewTime(now.Add(-time.Hour))
	for _, tc := range []struct {
		name   string
		daemon bool
		state  string
	}{{"game", false, "ready"}, {"daemon", true, "draining"}} {
		t.Run(tc.name, func(t *testing.T) {
			p := testPool("cheap", 10).pool
			n := templateNode(p, "cheap-host")
			n.Status.Conditions = []core.NodeCondition{{Type: core.NodeReady, Status: core.ConditionTrue}}
			p.Status.Nodes = []api.PoolNode{
				{Name: n.Name, ProviderID: "vm", State: "ready", CreatedAt: old, EmptySince: &old},
			}
			pod := job()
			pod.Name = "work"
			pod.Namespace = "game"
			pod.Spec.NodeName = n.Name
			if tc.daemon {
				controller := true
				pod.OwnerReferences = []metav1.OwnerReference{
					{APIVersion: "apps/v1", Kind: "DaemonSet", Name: "fixture", Controller: &controller},
				}
			}
			cloud := &memoryCloud{
				instances: map[string]Instance{n.Name: {Name: n.Name, ID: "vm", Created: old.Time}},
			}
			r := rig(t, p, cloud, interceptor.Funcs{}, n, &pod)
			tick(t, r)
			s := status(t, r, p).Nodes[0]
			if s.State != tc.state || (!tc.daemon && s.EmptySince != nil) {
				t.Fatalf("idle accounting: %+v", s)
			}
		})
	}
}

func TestUnknownInventoryBlocksGlobalPurchases(t *testing.T) {
	a := testPool("healthy", 10).pool
	a.Spec.MinNodes = 1
	b := testPool("unreadable", 25).pool
	b.Spec.CredentialsSecretRef.Name = "cloud"
	cloud := &memoryCloud{instances: map[string]Instance{}}
	r := rig(t, a, cloud, interceptor.Funcs{}, b)
	r.provider = func(p *api.NodePool, token, firewall string) (Provider, error) {
		if p.Name == b.Name {
			return &memoryCloud{listErr: errors.New("offline")}, nil
		}
		return cloud, nil
	}
	_, err := r.Reconcile(context.Background(), ctrl.Request{})
	if err == nil || cloud.creates != 0 {
		t.Fatalf("incomplete global inventory: %v, creates %d", err, cloud.creates)
	}
}
