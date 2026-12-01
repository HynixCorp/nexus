package controlplane

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/google/uuid"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/watch"
	toolscache "k8s.io/client-go/tools/cache"
	"sigs.k8s.io/controller-runtime/pkg/cache"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/apiutil"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/client/interceptor"
)

// AcceptUnboundWorkloadTokens is for the Kubernetes-free development mode only.
// A workload token whose server_uid names a MinecraftServer that does not exist
// is accepted as if it were bound to a live server, so a hand-minted
// server-scoped token works without a cluster. The token keeps the narrow
// permissions of an issued workload credential. A token naming a server that
// does exist is still checked against that object. Call it before serving.
func (s *Service) AcceptUnboundWorkloadTokens() { s.unboundWorkloadTokens = true }

// unboundWorkloadToken reports whether development mode accepts a workload
// token whose MinecraftServer is missing from the catalog.
func (s *Service) unboundWorkloadToken(lookup error) bool {
	return s.unboundWorkloadTokens && lookup != nil && client.IgnoreNotFound(lookup) == nil
}

// DevCatalog is an in-memory Kubernetes API for the development mode. It is a
// controller-runtime fake client seeded with the static catalog, plus watch-fed
// informers so the control plane's event handlers observe objects exactly as
// they do in a cluster. Writes from the control plane (new MinecraftServers,
// issued Secrets, fleet demand) stay in memory and are lost on restart.
//
// Like an API server it assigns UIDs and creation timestamps to new objects and
// advances metadata.generation when a spec changes. Nothing reconciles the
// objects: servers created in development never boot.
type DevCatalog struct {
	client.WithWatch
	namespace string
	scheme    *runtime.Scheme

	mu        sync.Mutex
	informers map[schemaKind]toolscache.SharedIndexInformer
	running   context.Context
}

type schemaKind struct{ group, version, kind string }

// NewDevCatalog returns an in-memory catalog for namespace seeded with objects.
func NewDevCatalog(namespace string, objects ...client.Object) (*DevCatalog, error) {
	if namespace == "" {
		return nil, errors.New("a namespace is required for the development catalog")
	}
	scheme := runtime.NewScheme()
	if err := api.AddToScheme(scheme); err != nil {
		return nil, err
	}
	if err := core.AddToScheme(scheme); err != nil {
		return nil, err
	}
	kube := fake.NewClientBuilder().WithScheme(scheme).
		WithStatusSubresource(&api.MinecraftServer{}, &api.ServerFleet{}, &api.NodePool{}).
		WithInterceptorFuncs(apiServerSemantics()).WithObjects(objects...).Build()
	return &DevCatalog{WithWatch: kube, namespace: namespace, scheme: scheme,
		informers: make(map[schemaKind]toolscache.SharedIndexInformer)}, nil
}

// Scheme returns the types the catalog serves.
func (c *DevCatalog) Scheme() *runtime.Scheme { return c.scheme }

// GetInformer returns the shared informer for the type of obj in the catalog's
// namespace, creating it on first use. An informer requested after Start runs
// at once. It satisfies the part of controller-runtime's cache.Cache that the
// control plane uses.
func (c *DevCatalog) GetInformer(_ context.Context, obj client.Object, _ ...cache.InformerGetOption) (cache.Informer, error) {
	gvk, err := apiutil.GVKForObject(obj, c.scheme)
	if err != nil {
		return nil, err
	}
	key := schemaKind{gvk.Group, gvk.Version, gvk.Kind}
	c.mu.Lock()
	defer c.mu.Unlock()
	if informer, found := c.informers[key]; found {
		return informer, nil
	}
	listKind := gvk.GroupVersion().WithKind(gvk.Kind + "List")
	newList := func() (client.ObjectList, error) {
		list, err := c.scheme.New(listKind)
		if err != nil {
			return nil, err
		}
		typed, ok := list.(client.ObjectList)
		if !ok {
			return nil, fmt.Errorf("%s is not a list type", listKind)
		}
		return typed, nil
	}
	if _, err := newList(); err != nil {
		return nil, err
	}
	example, err := c.scheme.New(gvk)
	if err != nil {
		return nil, err
	}
	source := &devListWatch{ListWatch: &toolscache.ListWatch{
		ListWithContextFunc: func(ctx context.Context, _ metav1.ListOptions) (runtime.Object, error) {
			list, err := newList()
			if err != nil {
				return nil, err
			}
			return list, c.List(ctx, list, client.InNamespace(c.namespace))
		},
		WatchFuncWithContext: func(ctx context.Context, _ metav1.ListOptions) (watch.Interface, error) {
			list, err := newList()
			if err != nil {
				return nil, err
			}
			return c.Watch(ctx, list, client.InNamespace(c.namespace))
		},
	}}
	informer := toolscache.NewSharedIndexInformer(source, example, 0,
		toolscache.Indexers{toolscache.NamespaceIndex: toolscache.MetaNamespaceIndexFunc})
	c.informers[key] = informer
	if c.running != nil {
		go informer.RunWithContext(c.running)
	}
	return informer, nil
}

// Start runs every informer until ctx ends. It returns nil on shutdown.
func (c *DevCatalog) Start(ctx context.Context) error {
	c.mu.Lock()
	if c.running != nil {
		c.mu.Unlock()
		return errors.New("the development catalog is already running")
	}
	c.running = ctx
	for _, informer := range c.informers {
		go informer.RunWithContext(ctx)
	}
	c.mu.Unlock()
	<-ctx.Done()
	return nil
}

// devListWatch tells the reflector that the fake client cannot stream an
// initial list over a watch, so it lists and then watches.
type devListWatch struct{ *toolscache.ListWatch }

func (*devListWatch) IsWatchListSemanticsUnSupported() bool { return true }

// apiServerSemantics adds what the API server does and the fake client does
// not: identities and timestamps on create, and generation bumps on spec
// changes, which retirement confirmations are compared against.
func apiServerSemantics() interceptor.Funcs {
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
		Create: func(ctx context.Context, kube client.WithWatch, obj client.Object, opts ...client.CreateOption) error {
			if obj.GetUID() == "" {
				obj.SetUID(types.UID(uuid.NewString()))
			}
			if created := obj.GetCreationTimestamp(); created.IsZero() {
				obj.SetCreationTimestamp(metav1.NewTime(time.Now().UTC().Truncate(time.Second)))
			}
			if obj.GetGeneration() == 0 {
				obj.SetGeneration(1)
			}
			return kube.Create(ctx, obj, opts...)
		},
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
