package operator

import (
	"strings"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/platform/workload"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/tools/events"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// secretRef returns the Secret and key a container variable is read from.
func secretRef(p *core.Pod, name string) (string, string) {
	for _, e := range p.Spec.Containers[0].Env {
		if e.Name == name && e.ValueFrom != nil && e.ValueFrom.SecretKeyRef != nil {
			return e.ValueFrom.SecretKeyRef.Name, e.ValueFrom.SecretKeyRef.Key
		}
	}
	return "", ""
}

func envValue(p *core.Pod, name string) string {
	for _, e := range p.Spec.Containers[0].Env {
		if e.Name == name {
			return e.Value
		}
	}
	return ""
}

func TestWorkloadTokenMountFollowsModeration(t *testing.T) {
	for _, tc := range []struct {
		kind       api.ServerKind
		moderation bool
		token      bool
		enforces   bool
	}{
		{api.KindLobby, false, true, false},
		{api.KindPersistent, false, true, false},
		{api.KindMinigame, false, false, false},
		{api.KindCustomGame, false, false, false},
		{api.KindLimbo, false, false, false},
		{api.KindLobby, true, true, true},
		{api.KindPersistent, true, true, true},
		{api.KindMinigame, true, true, true},
		{api.KindCustomGame, true, true, true},
		{api.KindLimbo, true, false, false},
	} {
		s, tpl := objects()
		s.Spec.Kind = tc.kind
		if tc.kind == api.KindPersistent {
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
		}
		// Templates and servers cannot supply or redirect the credential variables.
		s.Spec.Env = []core.EnvVar{{Name: "NEXUS_TOKEN_FILE", Value: "/data/token"}, {Name: "NEXUS_MODERATION_ENABLED", Value: "true"}}
		cfg := testConfig
		cfg.PaperModeration = tc.moderation
		p, err := buildPod(s, tpl, cfg)
		if err != nil {
			t.Fatal(err)
		}
		name, key := secretRef(p, "NEXUS_TOKEN")
		if mounted := name == "nexus-token-test-01" && key == "NEXUS_TOKEN"; mounted != tc.token || (name != "") != tc.token {
			t.Fatalf("%s moderation=%v: token reference %q/%q", tc.kind, tc.moderation, name, key)
		}
		wantFile := ""
		if tc.token {
			wantFile = "/var/run/nexus/token/NEXUS_TOKEN"
		}
		if got := envValue(p, "NEXUS_TOKEN_FILE"); got != wantFile {
			t.Fatalf("%s moderation=%v: token file %q", tc.kind, tc.moderation, got)
		}
		if got := envValue(p, "NEXUS_MODERATION_ENABLED") == "true"; got != tc.enforces {
			t.Fatalf("%s moderation=%v: enforcement flag %v", tc.kind, tc.moderation, got)
		}
		var volume *core.SecretVolumeSource
		for _, v := range p.Spec.Volumes {
			if v.Name == "token" {
				volume = v.Secret
			}
		}
		mounted := false
		for _, m := range p.Spec.Containers[0].VolumeMounts {
			mounted = mounted || m.Name == "token" && m.MountPath == workload.TokenMountPath && m.ReadOnly
		}
		if (volume != nil) != tc.token || mounted != tc.token {
			t.Fatalf("%s moderation=%v: token volume %v mounted=%v", tc.kind, tc.moderation, volume, mounted)
		}
		// A token issued after the pod started must still reach the file.
		if tc.token && (volume.SecretName != "nexus-token-test-01" || volume.Optional == nil || !*volume.Optional ||
			len(volume.Items) != 1 || volume.Items[0].Path != "NEXUS_TOKEN") {
			t.Fatalf("token volume %+v", volume)
		}
	}
}

func TestPerServerNATSSecretReplacesRoleSecrets(t *testing.T) {
	for _, kind := range []api.ServerKind{api.KindLobby, api.KindMinigame, api.KindPersistent} {
		s, tpl := objects()
		s.Spec.Kind = kind
		if kind == api.KindPersistent {
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
		}
		cfg := testConfig
		cfg.NATSSecret, cfg.LobbyNATSSecret, cfg.NATSKey, cfg.PerServerNATS = "role-agent", "role-lobby", "url", true
		p, err := buildPod(s, tpl, cfg)
		if err != nil {
			t.Fatal(err)
		}
		if name, key := secretRef(p, "NEXUS_NATS_URL"); name != "nexus-nats-server-test-01" || key != "NEXUS_NATS_URL" {
			t.Fatalf("%s reads its broker URL from %q/%q", kind, name, key)
		}
		for _, e := range p.Spec.Containers[0].Env {
			if e.Name == "NEXUS_NATS_URL" && (e.Value != "" || e.ValueFrom.SecretKeyRef.Optional != nil) {
				t.Fatalf("%s can start without its own broker login: %+v", kind, e)
			}
		}
	}
}

func TestPerServerNATSSecretGatesLaunch(t *testing.T) {
	s, tpl := objects()
	s.Spec.Kind = api.KindMinigame
	c := fakeAPI(t, s, tpl)
	now := time.Unix(5000, 0)
	cfg := testConfig
	cfg.PerServerNATS, cfg.CredentialWait = true, time.Minute
	recorder := events.NewFakeRecorder(10)
	r := &ServerReconciler{Client: c, PodConfig: cfg, Events: recorder, Now: func() time.Time { return now }}
	key := client.ObjectKeyFromObject(s)
	waiting := func(reason string) {
		t.Helper()
		if res := step(t, r, key); res.RequeueAfter == 0 {
			t.Fatal("no retry while the broker login is missing")
		}
		cr := assertPhase(t, c, key, api.PhasePending)
		condition := meta.FindStatusCondition(cr.Status.Conditions, "CredentialsReady")
		if condition == nil || condition.Status != metav1.ConditionFalse || condition.Reason != reason ||
			!strings.Contains(condition.Message, "nexus-nats-server-test-01") {
			t.Fatalf("credentials condition %+v", condition)
		}
		if !kerrors.IsNotFound(c.Get(t.Context(), key, &core.Pod{})) {
			t.Fatal("pod started without its own broker login")
		}
	}
	waiting("AwaitingIssuer")
	// Unlike a control-plane token, a missing broker login never degrades to a start.
	now = now.Add(2 * time.Minute)
	waiting("IssuerDelayed")
	warned := false
	for len(recorder.Events) > 0 {
		warned = warned || strings.Contains(<-recorder.Events, "Warning BrokerCredentialsMissing")
	}
	if !warned {
		t.Fatal("missing broker login was not reported")
	}

	// A Secret that is not owned by this server incarnation is not a login for it.
	secret := &core.Secret{
		ObjectMeta: metav1.ObjectMeta{Name: "nexus-nats-server-test-01", Namespace: s.Namespace},
		Data:       map[string][]byte{"NEXUS_NATS_URL": []byte("nats://nexus-server-test-01:secret@bus:4222")},
	}
	if err := c.Create(t.Context(), secret); err != nil {
		t.Fatal(err)
	}
	waiting("IssuerDelayed")
	secret.OwnerReferences = []metav1.OwnerReference{{APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: s.Name, UID: "earlier-uid"}}
	if err := c.Update(t.Context(), secret); err != nil {
		t.Fatal(err)
	}
	waiting("IssuerDelayed")
	secret.OwnerReferences[0].UID = s.UID
	if err := c.Update(t.Context(), secret); err != nil {
		t.Fatal(err)
	}
	waiting("IssuerDelayed")
	secret.Annotations = map[string]string{workload.TokenGenerationAnnotation: "0"}
	if err := c.Update(t.Context(), secret); err != nil {
		t.Fatal(err)
	}
	step(t, r, key)
	var p core.Pod
	fetch(t, c, key, &p)
	if name, _ := secretRef(&p, "NEXUS_NATS_URL"); name != secret.Name {
		t.Fatalf("pod reads its broker URL from %q", name)
	}
}
