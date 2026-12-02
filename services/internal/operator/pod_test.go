package operator

import (
	"encoding/json"
	"reflect"
	"strings"
	"testing"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
)

var testConfig = PodConfig{Secret: "runtime", DataSize: "10Gi", ControlPlaneURL: "http://cp:8080", NATSURL: "nats://bus:4222", S3Endpoint: "http://store:9000", S3Bucket: "nexus", S3Region: "local"}

func objects() (*api.MinecraftServer, *api.ServerTemplate) {
	t := &api.ServerTemplate{ObjectMeta: meta.ObjectMeta{Name: "lobby", Namespace: "games"}, Spec: api.ServerTemplateSpec{Kind: api.KindLobby, GameType: "lobby", Image: "example/paper:1", Plugins: []string{"core.jar"}, MemoryMB: 2048, DefaultSettings: map[string]string{"a": "1", "b": "2"}}}
	s := &api.MinecraftServer{ObjectMeta: meta.ObjectMeta{Name: "test-01", Namespace: "games", UID: "server-uid"}, Spec: api.MinecraftServerSpec{ServerID: "test-01", TemplateRef: t.Name, Settings: map[string]string{"b": "3"}}}
	return s, t
}
func TestBuildPod(t *testing.T) {
	for _, tc := range []struct {
		name     string
		kind     api.ServerKind
		mode     api.PersistenceMode
		grace    int64
		priority string
	}{
		{"lobby", api.KindLobby, api.PersistenceEphemeral, 30, "nexus-lobby"}, {"snapshot", api.KindPersistent, api.PersistenceSnapshot, 600, "nexus-persistent"}, {"custom", api.KindCustomGame, api.PersistenceEphemeral, 30, "nexus-minigame"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, tpl := objects()
			s.Spec.Kind = tc.kind
			s.Spec.Persistence.Mode = tc.mode
			tpl.Spec.Placement = api.PlacementSpec{NodeSelector: map[string]string{"storage": "ssd"}, NodePool: "premium", Region: "nyc"}
			s.Spec.Placement.Region = "fra"
			s.Spec.Env = []core.EnvVar{{Name: "EXTRA", Value: "local"}, {Name: "NEXUS_TOKEN", Value: "override"}}
			tpl.Spec.Env = []core.EnvVar{{Name: "EXTRA", Value: "template"}}
			tpl.Spec.Files = []api.TemplateFile{{Source: "s3://bucket/arena.tar.zst", Path: "world"}}
			s.Spec.Resources.Limits = core.ResourceList{core.ResourceMemory: resource.MustParse("1536Mi")}
			p, err := buildPod(s, tpl, testConfig)
			if err != nil {
				t.Fatal(err)
			}
			spec := p.Spec
			c := spec.Containers[0]
			if len(spec.Containers) != 1 || c.Image != tpl.Spec.Image || len(c.Command)+len(c.Args) != 0 {
				t.Fatal("runtime entrypoint", spec.Containers)
			}
			if !meta.IsControlledBy(p, s) || p.Labels[api.LabelServerID] != s.Name || spec.ServiceAccountName != agentName(s.Name) {
				t.Fatal("pod identity")
			}
			if spec.NodeSelector[api.LabelNodeGroup] != "premium" || spec.NodeSelector[api.LabelRegion] != "fra" || spec.NodeSelector["storage"] != "ssd" {
				t.Fatal(spec.NodeSelector)
			}
			pref := spec.Affinity.NodeAffinity.PreferredDuringSchedulingIgnoredDuringExecution[0]
			expr := pref.Preference.MatchExpressions[0]
			if pref.Weight != 100 || expr.Key != api.LabelNodePool || expr.Values[0] != "dedicated" || spec.Tolerations[0].Key != api.TaintBurst || spec.Tolerations[0].Effect != core.TaintEffectNoSchedule || spec.PriorityClassName != tc.priority {
				t.Fatal("placement")
			}
			if (spec.Affinity.PodAntiAffinity != nil) != (tc.kind == api.KindLobby) {
				t.Fatal("spread")
			}
			if *spec.TerminationGracePeriodSeconds != tc.grace || c.ReadinessProbe.HTTPGet.Path != "/readyz" || c.LivenessProbe.HTTPGet.Port.IntVal != 9101 || c.Ports[0].ContainerPort != 25565 {
				t.Fatal("probes/grace")
			}
			if !*spec.SecurityContext.RunAsNonRoot || !*c.SecurityContext.ReadOnlyRootFilesystem || *c.SecurityContext.AllowPrivilegeEscalation || spec.Volumes[0].EmptyDir.SizeLimit.String() != "10Gi" {
				t.Fatal("security/storage")
			}
			env := map[string]core.EnvVar{}
			for _, e := range c.Env {
				env[e.Name] = e
			}
			for k, v := range map[string]string{"NEXUS_SETTINGS": `{"a":"1","b":"3"}`, "NEXUS_PLUGINS": "core.jar", "NEXUS_MEMORY_MB": "1536", "JAVA_TOOL_OPTIONS": "-Xmx1152m", "NEXUS_SNAPSHOT_PREFIX": "servers/test-01/", "EXTRA": "local", "NEXUS_PERSISTENCE_MODE": string(tc.mode)} {
				if env[k].Value != v {
					t.Fatalf("%s=%q want %q", k, env[k].Value, v)
				}
			}
			wantRestart := core.RestartPolicyNever
			if tc.mode == api.PersistenceSnapshot {
				wantRestart = core.RestartPolicyOnFailure
			}
			if spec.RestartPolicy != wantRestart {
				t.Fatal(spec.RestartPolicy)
			}
			refs := map[string]string{"NEXUS_VELOCITY_SECRET": "runtime", "NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID": "nexus-template-reader", "NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY": "nexus-template-reader"}
			if tc.kind == api.KindLobby || tc.kind == api.KindPersistent || tc.kind == api.KindCustomGame {
				refs["NEXUS_TOKEN"] = "nexus-token-" + s.Name
			}
			if tc.mode == api.PersistenceSnapshot {
				refs["AWS_ACCESS_KEY_ID"] = "nexus-snapshot-" + s.Name
				refs["AWS_SECRET_ACCESS_KEY"] = "nexus-snapshot-" + s.Name
			}
			for _, k := range []string{"NEXUS_TOKEN", "NEXUS_VELOCITY_SECRET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID", "NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY"} {
				e, ok := env[k]
				if want := refs[k]; (want != "") != ok || ok && (e.ValueFrom == nil || e.ValueFrom.SecretKeyRef.Name != want || e.ValueFrom.SecretKeyRef.Key != strings.TrimPrefix(k, "NEXUS_TEMPLATE_")) {
					t.Fatalf("unexpected %s reference: %+v", k, e)
				}
			}
			var files []api.TemplateFile
			if json.Unmarshal([]byte(env["NEXUS_TEMPLATE_FILES"].Value), &files) != nil || !reflect.DeepEqual(files, tpl.Spec.Files) {
				t.Fatal(files)
			}
			again, err := buildPod(s, tpl, testConfig)
			if err != nil || again.Annotations[podHash] != p.Annotations[podHash] {
				t.Fatal("unstable hash")
			}
		})
	}
}

func TestTemplateValidation(t *testing.T) {
	for _, tc := range []struct {
		name string
		edit func(*api.ServerTemplateSpec)
	}{
		{"missing image", func(s *api.ServerTemplateSpec) { s.Image = "" }}, {"plugin path", func(s *api.ServerTemplateSpec) { s.Plugins = []string{"../core.jar"} }}, {"escaping file", func(s *api.ServerTemplateSpec) {
			s.Files = []api.TemplateFile{{Source: "s3://maps/foo", Path: "../world"}}
		}}, {"option", func(s *api.ServerTemplateSpec) { s.Options = []api.TemplateOption{{Key: "mode", Type: "enum"}} }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, tpl := objects()
			tc.edit(&tpl.Spec)
			if validateTemplate(tpl) == nil {
				t.Fatal("invalid template accepted")
			}
		})
	}
}

func TestConfigMapProjection(t *testing.T) {
	s, tpl := objects()
	tpl.Spec.Files = []api.TemplateFile{
		{Source: "configmap://example/ops.json", Path: "ops.json"},
		{Source: "configmap://example/ops.json", Path: "previous/ops.json"},
		{Source: "configmap://example/rules.txt", Path: "rules.txt"},
	}
	p, err := buildPod(s, tpl, testConfig)
	if err != nil {
		t.Fatal(err)
	}
	sources := p.Spec.Volumes[2].Projected.Sources
	if len(sources) != 2 || sources[1].ConfigMap.Items[0].Path != "example/rules.txt" || !p.Spec.Containers[0].VolumeMounts[2].ReadOnly {
		t.Fatal(sources)
	}
}

func TestLobbyNATSIdentity(t *testing.T) {
	for _, kind := range []api.ServerKind{api.KindLobby, api.KindLimbo, api.KindMinigame, api.KindCustomGame, api.KindPersistent} {
		s, tpl := objects()
		s.Spec.Kind = kind
		if kind == api.KindPersistent {
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
		}
		cfg := testConfig
		cfg.NATSSecret = "game-bus"
		cfg.LobbyNATSSecret = "lobby-bus"
		cfg.NATSKey = "url"
		p, err := buildPod(s, tpl, cfg)
		if err != nil {
			t.Fatal(err)
		}
		want := "game-bus"
		if kind == api.KindLobby {
			want = "lobby-bus"
		}
		found := false
		for _, e := range p.Spec.Containers[0].Env {
			if e.Name == "NEXUS_NATS_URL" {
				found = true
				if e.ValueFrom.SecretKeyRef.Name != want || e.ValueFrom.SecretKeyRef.Key != "url" || e.Value != "" {
					t.Fatal(e)
				}
			}
		}
		if !found {
			t.Fatal("missing NATS identity")
		}
	}
}

func TestHeapMBReservesNativeBudget(t *testing.T) {
	for _, tc := range []struct{ limit, want int64 }{
		{256, 128}, {704, 448}, {896, 640}, {1024, 768}, {2048, 1536}, {4096, 3072},
	} {
		if got := HeapMB(tc.limit); got != tc.want {
			t.Errorf("HeapMB(%d) = %d, want %d", tc.limit, got, tc.want)
		}
	}
}
