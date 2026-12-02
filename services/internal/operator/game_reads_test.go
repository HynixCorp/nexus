package operator

import (
	"testing"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
)

func TestGameReadCredentialMount(t *testing.T) {
	for _, tc := range []struct {
		kind  api.ServerKind
		mount bool
	}{
		{api.KindMinigame, true},
		{api.KindCustomGame, true},
		{api.KindLimbo, false},
	} {
		t.Run(string(tc.kind), func(t *testing.T) {
			s, tpl := objects()
			s.Spec.Kind = tc.kind
			cfg := testConfig
			cfg.GameServerReads = true
			pod, err := buildPod(s, tpl, cfg)
			if err != nil {
				t.Fatal(err)
			}
			file := envValue(pod, workload.TokenFileVariable)
			if (file == workload.TokenMountPath+"/"+workload.TokenKey) != tc.mount {
				t.Fatalf("unexpected credential file %q", file)
			}
			if enabled := envValue(pod, "NEXUS_MODERATION_ENABLED"); enabled != "" {
				t.Fatalf("read access unexpectedly activated moderation %q", enabled)
			}
		})
	}
}
