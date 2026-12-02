package operator

import (
	"testing"

	core "k8s.io/api/core/v1"
)

func TestPodSourceOfferUsesDeploymentURL(t *testing.T) {
	server, template := objects()
	server.Spec.Env = []core.EnvVar{{Name: "NEXUS_SOURCE_URL", Value: "https://untrusted.example"}}
	cfg := testConfig
	cfg.SourceURL = "https://code.example/nexus/tree/release"
	pod, err := buildPod(server, template, cfg)
	if err != nil {
		t.Fatal(err)
	}
	if got := envValue(pod, "NEXUS_SOURCE_URL"); got != cfg.SourceURL {
		t.Fatalf("source URL = %q, want %q", got, cfg.SourceURL)
	}
}
