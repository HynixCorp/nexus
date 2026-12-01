package operator

import (
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
)

func TestObservedPhase(t *testing.T) {
	for _, tc := range []struct {
		pod          core.PodPhase
		agent        string
		ready, drain bool
		want         api.ServerPhase
	}{
		{core.PodPending, "", false, false, api.PhasePending}, {core.PodRunning, "restoring", false, false, api.PhaseRestoring}, {core.PodRunning, "starting", false, false, api.PhaseStarting}, {core.PodRunning, "ready", false, false, api.PhaseStarting}, {core.PodRunning, "ready", true, false, api.PhaseReady}, {core.PodRunning, "ready", true, true, api.PhaseDraining}, {core.PodRunning, "uploading", false, false, api.PhaseHibernating}, {core.PodRunning, "stopping", false, false, api.PhaseStopping}, {core.PodSucceeded, "", false, false, api.PhaseTerminated}, {core.PodFailed, "ready", true, false, api.PhaseFailed},
	} {
		t.Run(string(tc.want), func(t *testing.T) {
			s, _ := objects()
			s.Annotations = map[string]string{api.AnnotationAgentState: tc.agent}
			if tc.drain {
				s.Annotations[api.AnnotationDrainRequested] = "true"
			}
			p := &core.Pod{Status: core.PodStatus{Phase: tc.pod}}
			if tc.ready {
				p.Status.Conditions = []core.PodCondition{{Type: core.PodReady, Status: core.ConditionTrue}}
			}
			if got := observedPhase(s, p); got != tc.want {
				t.Fatalf("got %s want %s", got, tc.want)
			}
		})
	}
}
func TestRunPolicy(t *testing.T) {
	now := time.Unix(10000, 0)
	for _, tc := range []struct {
		name     string
		kind     api.ServerKind
		players  int32
		activity time.Duration
		life     int32
		due      bool
		delay    time.Duration
	}{
		{"idle persistent", api.KindPersistent, 0, -time.Minute, 0, true, 0}, {"online", api.KindPersistent, 1, -time.Minute, 0, false, 0}, {"deadline", api.KindCustomGame, 0, -20 * time.Second, 0, false, 40 * time.Second}, {"lobby stays warm", api.KindLobby, 0, -time.Minute, 0, false, 0}, {"lifetime with players", api.KindCustomGame, 4, 0, 120, true, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, tpl := objects()
			s.Spec.Kind = tc.kind
			if tc.kind == api.KindPersistent {
				s.Spec.Persistence.Mode = api.PersistenceSnapshot
			}
			s.Spec.Lifecycle.IdleTimeoutSeconds = 60
			s.Spec.Lifecycle.MaxLifetimeSeconds = tc.life
			p, err := buildPod(s, tpl, testConfig)
			if err != nil {
				t.Fatal(err)
			}
			st := api.MinecraftServerStatus{ReadyTime: timestamp(now.Add(-2 * time.Minute)), StartedTime: timestamp(now.Add(-2 * time.Minute)), LastActivityTime: timestamp(now.Add(tc.activity)), Players: tc.players}
			due, delay, _ := runPolicy(p, st, now, false)
			if due != tc.due || delay != tc.delay {
				t.Fatalf("got %v/%v", due, delay)
			}
		})
	}
}
