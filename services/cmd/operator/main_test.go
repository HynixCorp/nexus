package main

import (
	"os"
	"testing"

	"github.com/InfinityZ25/nexus/services/internal/operator"
	core "k8s.io/api/core/v1"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
)

func TestResolveNATSSecret(t *testing.T) {
	t.Setenv("POD_NAMESPACE", "games")
	name, err := os.Hostname()
	if err != nil {
		t.Fatal(err)
	}
	scheme := runtime.NewScheme()
	if err := core.AddToScheme(scheme); err != nil {
		t.Fatal(err)
	}
	pod := &core.Pod{ObjectMeta: meta.ObjectMeta{Name: name, Namespace: "games"}, Spec: core.PodSpec{Containers: []core.Container{{Name: "operator", Env: []core.EnvVar{{Name: "NEXUS_NATS_URL", ValueFrom: &core.EnvVarSource{SecretKeyRef: &core.SecretKeySelector{LocalObjectReference: core.LocalObjectReference{Name: "bus-access"}, Key: "url"}}}}}}}}
	reader := fake.NewClientBuilder().WithScheme(scheme).WithObjects(pod).Build()
	for _, tc := range []struct{ name, url, secret, wantURL, wantSecret string }{
		{"public", "nats://bus:4222", "", "nats://bus:4222", ""},
		{"explicit", "nats://example@bus:4222", "custom", "", "custom"},
		{"from deployment", "nats://example@bus:4222", "", "", "bus-access"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cfg := operator.PodConfig{NATSURL: tc.url, NATSSecret: tc.secret}
			if err := resolveNATSSecret(reader, &cfg); err != nil {
				t.Fatal(err)
			}
			if cfg.NATSURL != tc.wantURL || cfg.NATSSecret != tc.wantSecret {
				t.Fatal("incorrect NATS Secret resolution")
			}
			if tc.name == "from deployment" && cfg.NATSKey != "url" {
				t.Fatal("incorrect key")
			}
		})
	}
}
