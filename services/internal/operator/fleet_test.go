package operator

import (
	"fmt"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func fleet() *api.ServerFleet {
	return &api.ServerFleet{ObjectMeta: metav1.ObjectMeta{Name: "practice", Namespace: "games", UID: "fleet-id"}, Spec: api.ServerFleetSpec{TemplateRef: "lobby", MaxReplicas: 6, Buffer: 1, SoftCapacity: 10, ScaleDownDelaySeconds: 30}}
}

type member struct {
	phase   api.ServerPhase
	state   string
	players int32
}

func TestPlanFleet(t *testing.T) {
	waiting := member{api.PhaseReady, "WAITING", 0}
	ingame := member{api.PhaseReady, "IN_GAME", 0}
	busy := member{api.PhaseReady, "WAITING", 1}
	pending := member{api.PhasePending, "", 0}
	for _, tc := range []struct {
		name                                       string
		kind                                       api.ServerKind
		members                                    []member
		demand, min, max, create, remove, joinable int32
	}{
		{"new", api.KindLobby, nil, 0, 2, 6, 2, 0, 0}, {"inflight", api.KindMinigame, []member{pending}, 0, 0, 6, 0, 0, 0}, {"in game", api.KindMinigame, []member{ingame}, 0, 0, 6, 1, 0, 0}, {"demand capped", api.KindMinigame, []member{ingame, waiting}, 100, 0, 3, 1, 0, 1}, {"surplus", api.KindMinigame, []member{ingame, busy, waiting, waiting}, 0, 0, 6, 0, 2, 3}, {"protected", api.KindMinigame, []member{ingame, busy, busy}, 0, 0, 1, 0, 0, 2}, {"lobby soft cap", api.KindLobby, []member{{api.PhaseReady, "", 10}}, 0, 0, 6, 1, 0, 0}, {"minigame capacity", api.KindMinigame, []member{{api.PhaseReady, "STARTING", 20}}, 0, 0, 6, 1, 0, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := fleet()
			f.Spec.MinReplicas = tc.min
			f.Spec.MaxReplicas = tc.max
			_, tpl := objects()
			tpl.Spec.Kind = tc.kind
			var members []api.MinecraftServer
			for i, m := range tc.members {
				s := newMember(f, tpl)
				s.Name = fmt.Sprint(i)
				s.Status = api.MinecraftServerStatus{Phase: m.phase, GameState: m.state, Players: m.players}
				members = append(members, *s)
			}
			p := planFleet(f, members, tc.demand)
			if p.create != tc.create || int32(len(p.remove)) != tc.remove || p.status.JoinableReplicas != tc.joinable {
				t.Fatal(p)
			}
			for _, s := range p.remove {
				if s.Status.Players > 0 || s.Status.GameState == "IN_GAME" {
					t.Fatalf("unsafe scale down: %v", s.Status)
				}
			}
		})
	}
}
func TestFleetReconcile(t *testing.T) {
	now := time.Unix(5000, 0)
	f := fleet()
	f.Annotations = map[string]string{api.AnnotationFleetDemand: "1"}
	_, tpl := objects()
	c := fakeAPI(t, f, tpl)
	r := &FleetReconciler{Client: c, Reader: c, Now: func() time.Time { return now }}
	key := client.ObjectKeyFromObject(f)
	step(t, r, key)
	step(t, r, key)
	var members api.MinecraftServerList
	if err := c.List(t.Context(), &members); err != nil {
		t.Fatal(err)
	}
	if len(members.Items) != 2 {
		t.Fatalf("created %d members", len(members.Items))
	}
	for i := range members.Items {
		s := &members.Items[i]
		if s.Spec.ServerID != s.Name || len(s.Name) != len(f.Name)+6 || !metav1.IsControlledBy(s, f) {
			t.Fatal(s.ObjectMeta)
		}
		s.Status = api.MinecraftServerStatus{Phase: api.PhaseReady, Players: int32(i)}
		if err := c.Status().Update(t.Context(), s); err != nil {
			t.Fatal(err)
		}
	}
	fetch(t, c, key, f)
	delete(f.Annotations, api.AnnotationFleetDemand)
	if err := c.Update(t.Context(), f); err != nil {
		t.Fatal(err)
	}
	if res := step(t, r, key); res.RequeueAfter != 30*time.Second {
		t.Fatal(res)
	}
	now = now.Add(29 * time.Second)
	if res := step(t, r, key); res.RequeueAfter != time.Second {
		t.Fatal(res)
	}
	now = now.Add(time.Second)
	step(t, r, key)
	step(t, r, key)
	if err := c.List(t.Context(), &members); err != nil {
		t.Fatal(err)
	}
	for _, s := range members.Items {
		if (s.Status.Players == 0) != (s.Spec.Lifecycle.DesiredState == api.DesiredTerminated) {
			t.Fatal(s)
		}
	}
	fetch(t, c, key, f)
	if f.Status.Replicas != 2 || f.Status.JoinableReplicas != 1 || f.Status.Players != 1 {
		t.Fatal(f.Status)
	}
}
