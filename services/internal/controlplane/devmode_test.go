package controlplane

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/platform"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	toolscache "k8s.io/client-go/tools/cache"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func writeCatalog(t *testing.T, files map[string]string) string {
	t.Helper()
	dir := t.TempDir()
	for name, content := range files {
		must(t, os.WriteFile(filepath.Join(dir, name), []byte(content), 0o600))
	}
	return dir
}

func TestLoadStaticCatalogReadsChartValuesAndManifests(t *testing.T) {
	values, err := os.ReadFile(filepath.Join("..", "..", "..", "deploy", "helm", "nexus", "values.yaml"))
	must(t, err)
	dir := writeCatalog(t, map[string]string{
		"a-values.yaml": string(values),
		"b-extra.yml": `serverTemplates:
  disabled:
    enabled: false
    spec: {displayName: Off, kind: Minigame, gameType: off, image: x}
---
apiVersion: nexus.jcedeno.us/v1alpha1
kind: ServerTemplate
metadata: {name: practice, namespace: nexus}
spec: {displayName: Practice, kind: Minigame, gameType: practice, image: nexus/paper:dev}
---
apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata: {name: paper-1}
spec: {kind: Lobby, gameType: lobby, templateRef: lobby}
status: {phase: Ready, podIP: 127.0.0.1, port: 25565}
`,
		"ignored.txt": "not yaml",
	})
	objects, err := LoadStaticCatalog(dir, "nexus")
	must(t, err)
	byName := map[string]client.Object{}
	for _, object := range objects {
		byName[kindOf(object)+"/"+object.GetName()] = object
		if object.GetNamespace() != "nexus" || object.GetUID() == "" || object.GetGeneration() != 1 {
			t.Fatalf("%s/%s: namespace %q, UID %q, generation %d", kindOf(object), object.GetName(),
				object.GetNamespace(), object.GetUID(), object.GetGeneration())
		}
	}
	for _, name := range []string{"lobby", "uhc", "survival-vanilla", "practice"} {
		if byName["ServerTemplate/"+name] == nil {
			t.Fatalf("missing template %s in %v", name, keysOf(byName))
		}
	}
	if byName["ServerTemplate/disabled"] != nil {
		t.Fatal("a disabled chart template was loaded")
	}
	if mode := byName["ServerTemplate/uhc"].(*api.ServerTemplate).Spec.Persistence.Mode; mode != api.PersistenceEphemeral {
		t.Fatalf("chart default persistence = %q", mode)
	}
	if mode := byName["ServerTemplate/survival-vanilla"].(*api.ServerTemplate).Spec.Persistence.Mode; mode != api.PersistenceSnapshot {
		t.Fatalf("explicit persistence = %q", mode)
	}
	if byName["ServerFleet/lobby"] == nil {
		t.Fatalf("chart fleets were not loaded: %v", keysOf(byName))
	}
	server := byName["MinecraftServer/paper-1"].(*api.MinecraftServer)
	if server.Status.Phase != api.PhaseReady || server.Status.Port != 25565 {
		t.Fatalf("seeded status = %+v", server.Status)
	}
	again, err := LoadStaticCatalog(dir, "nexus")
	must(t, err)
	for _, object := range again {
		if object.GetUID() != byName[kindOf(object)+"/"+object.GetName()].GetUID() {
			t.Fatalf("UID of %s changed between loads", object.GetName())
		}
	}
}

func keysOf(objects map[string]client.Object) []string {
	var keys []string
	for key := range objects {
		keys = append(keys, key)
	}
	return keys
}

func TestLoadStaticCatalogRejectsMistakes(t *testing.T) {
	template := "apiVersion: nexus.jcedeno.us/v1alpha1\nkind: ServerTemplate\nmetadata: {name: lobby}\nspec: {displayName: L, kind: Lobby, gameType: lobby, image: x}\n"
	for _, test := range []struct {
		name, content, want string
	}{
		{"other namespace", strings.Replace(template, "{name: lobby}", "{name: lobby, namespace: prod}", 1), `namespace "prod"`},
		{"unknown kind", "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: x}\n", "apiVersion"},
		{"foreign kind", "apiVersion: nexus.jcedeno.us/v1alpha1\nkind: NodePool\nmetadata: {name: x}\n", "not part of the static catalog"},
		{"unknown field", strings.Replace(template, "image: x", "image: x, imagee: y", 1), "imagee"},
		{"duplicate", template + "---\n" + template, "already defined"},
		{"unnamed", strings.Replace(template, "{name: lobby}", "{}", 1), "no metadata.name"},
		{"unrelated document", "replicas: 3\n", "neither a Nexus manifest"},
	} {
		t.Run(test.name, func(t *testing.T) {
			_, err := LoadStaticCatalog(writeCatalog(t, map[string]string{"catalog.yaml": test.content}), "nexus")
			if err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("error = %v, want %q", err, test.want)
			}
		})
	}
	if _, err := LoadStaticCatalog(filepath.Join(t.TempDir(), "missing"), "nexus"); err == nil {
		t.Fatal("a missing catalog was accepted")
	}
	// A single file works as well as a directory.
	file := filepath.Join(writeCatalog(t, map[string]string{"one.yaml": template}), "one.yaml")
	if objects, err := LoadStaticCatalog(file, "nexus"); err != nil || len(objects) != 1 {
		t.Fatalf("single file = %v, %v", objects, err)
	}
}

func TestDevCatalogInformersObserveSeededAndCreatedObjects(t *testing.T) {
	catalog, err := NewDevCatalog("nexus", survivalTemplate())
	must(t, err)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	informer, err := catalog.GetInformer(ctx, &api.MinecraftServer{})
	must(t, err)
	templates, err := catalog.GetInformer(ctx, &api.ServerTemplate{})
	must(t, err)
	if again, _ := catalog.GetInformer(ctx, &api.ServerTemplate{}); again != templates {
		t.Fatal("informers must be shared per type")
	}
	added := make(chan *api.MinecraftServer, 4)
	_, err = informer.AddEventHandler(toolscache.ResourceEventHandlerFuncs{AddFunc: func(obj any) {
		added <- obj.(*api.MinecraftServer)
	}})
	must(t, err)
	go func() { _ = catalog.Start(ctx) }()
	if !toolscache.WaitForCacheSync(ctx.Done(), informer.HasSynced, templates.HasSynced) {
		t.Fatal("informers did not sync")
	}
	if seeded := templates.(toolscache.SharedIndexInformer).GetStore().ListKeys(); len(seeded) != 1 || seeded[0] != "nexus/survival" {
		t.Fatalf("seeded templates = %v", seeded)
	}
	server := &api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: "created", Namespace: "nexus"},
		Spec: api.MinecraftServerSpec{Kind: api.KindPersistent, TemplateRef: "survival"}}
	must(t, catalog.Create(ctx, server))
	select {
	case observed := <-added:
		if observed.UID == "" || observed.Generation != 1 || observed.CreationTimestamp.IsZero() {
			t.Fatalf("created object lacks API server metadata: %+v", observed.ObjectMeta)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the informer did not observe a created MinecraftServer")
	}
	// A spec change advances the generation like the API server does.
	server.Spec.MaxPlayers = 12
	must(t, catalog.Update(ctx, server))
	var stored api.MinecraftServer
	must(t, catalog.Get(ctx, client.ObjectKeyFromObject(server), &stored))
	if stored.Generation != 2 {
		t.Fatalf("generation after a spec update = %d", stored.Generation)
	}
	// Late informers start at once once the catalog runs.
	fleets, err := catalog.GetInformer(ctx, &api.ServerFleet{})
	must(t, err)
	if !toolscache.WaitForCacheSync(ctx.Done(), fleets.HasSynced) {
		t.Fatal("a late informer did not start")
	}
}

func TestUnboundWorkloadTokensOnlyInDevMode(t *testing.T) {
	live := &api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: "live", Namespace: "nexus", UID: "uid-live"},
		Spec: api.MinecraftServerSpec{Kind: api.KindPersistent, TemplateRef: "survival"}}
	catalog, err := NewDevCatalog("nexus", live)
	must(t, err)
	s, err := NewService(DefaultConfig(), NewMemoryStore(), catalog, &fakeBus{}, quietLogger())
	must(t, err)
	ctx := t.Context()
	missing := platform.Claims{Role: "server", Subject: "server:paper-1", ServerUID: "dev-paper-1", ExpiresAt: time.Now().Add(time.Hour).Unix()}
	wrongUID := platform.Claims{Role: "server", Subject: "server:live", ServerUID: "someone-else", ExpiresAt: missing.ExpiresAt}
	if s.isCurrentServerCredential(ctx, missing) {
		t.Fatal("production must refuse a workload token without a live MinecraftServer")
	}
	s.AcceptUnboundWorkloadTokens()
	if !s.isCurrentServerCredential(ctx, missing) {
		t.Fatal("development mode must accept a workload token for a missing MinecraftServer")
	}
	if s.isCurrentServerCredential(ctx, wrongUID) {
		t.Fatal("a token naming an existing MinecraftServer must still match its UID")
	}
	if s.isCurrentServerCredential(ctx, platform.Claims{Role: "server", Subject: "proxy:edge", ServerUID: "x"}) {
		t.Fatal("only server:<id> subjects are workload credentials")
	}
}
