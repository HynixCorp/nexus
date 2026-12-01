package operator

import (
	"context"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestEmptyRetirementWaitsForAdmission(t *testing.T) {
	for _, reason := range []string{"drift", "idle", "lifetime"} {
		t.Run(reason, func(t *testing.T) {
			s, tpl := objects()
			s.Spec.Kind = api.KindPersistent
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
			s.Spec.Lifecycle.DesiredState = api.DesiredRunning
			s.Annotations = map[string]string{}
			switch reason {
			case "idle":
				s.Spec.Lifecycle.IdleTimeoutSeconds = 60
			case "lifetime":
				s.Spec.Lifecycle.MaxLifetimeSeconds = 60
				s.Annotations[lifetimeWaitForEmpty] = "true"
			}
			c := fakeAPI(t, s, tpl, writerSecret(s))
			key := client.ObjectKeyFromObject(s)
			now := time.Unix(9000, 0)
			r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
			step(t, r, key)
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationPlayers] = "0" })
			var pod core.Pod
			fetch(t, c, key, &pod)
			pod.Status.Conditions = []core.PodCondition{{Type: core.PodReady, Status: core.ConditionTrue}}
			if err := c.Status().Update(t.Context(), &pod); err != nil {
				t.Fatal(err)
			}
			step(t, r, key)
			if reason == "drift" {
				editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Image = "new-image" })
			}
			now = now.Add(time.Minute)
			step(t, r, key)
			step(t, r, key)
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationDrainAck] = "previous" })
			now = now.Add(time.Minute)
			step(t, r, key)
			draining := assertPhase(t, c, key, api.PhaseDraining)
			if draining.Annotations[api.AnnotationRetirementID] == "" || draining.Annotations[api.AnnotationSaveRequest] != "" {
				t.Fatalf("stale acknowledgement committed retirement: %v", draining.Annotations)
			}
			// Admission was still open after the last zero observation.
			editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationPlayers] = "1" })
			step(t, r, key)
			step(t, r, key)
			live := assertPhase(t, c, key, api.PhaseReady)
			if live.Spec.Lifecycle.DesiredState != api.DesiredRunning || live.Annotations[api.AnnotationDrainRequested] != "" || live.Annotations[api.AnnotationSaveRequest] != "" {
				t.Fatal(live.Annotations)
			}
			fetch(t, c, key, &pod)
		})
	}
}

func TestSnapshotRecycle(t *testing.T) {
	for _, tc := range []struct {
		name    string
		restart bool
		desired api.DesiredState
	}{
		{"hibernate", false, api.DesiredRunning},
		{"restart", true, api.DesiredRunning},
		{"explicit sleep wins", true, api.DesiredHibernated},
		{"explicit delete wins", true, api.DesiredTerminated},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, tpl := objects()
			s.Spec.Kind = api.KindPersistent
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
			s.Spec.Lifecycle.DesiredState = api.DesiredRunning
			c := fakeAPI(t, s, tpl, writerSecret(s))
			key := client.ObjectKeyFromObject(s)
			now := time.Unix(5000, 0)
			r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
			step(t, r, key)
			var pod core.Pod
			fetch(t, c, key, &pod)
			pod.UID = "original"
			pod.Spec.NodeName = "worker"
			if err := c.Update(t.Context(), &pod); err != nil {
				t.Fatal(err)
			}
			editServer(t, c, key, func(s *api.MinecraftServer) {
				s.Spec.Lifecycle.DesiredState = tc.desired
				s.Annotations[api.AnnotationShutdownRequested] = "true"
				if tc.restart {
					s.Annotations[restartOnRecycle] = "true"
				}
			})
			step(t, r, key)
			step(t, r, key)
			now = now.Add(time.Minute)
			step(t, r, key)
			fetch(t, c, key, s)
			id := s.Annotations[api.AnnotationRetirementID]
			if id == "" || s.Annotations[api.AnnotationSaveRequest] != id {
				t.Fatal(s.Annotations)
			}
			r.Manifest = func(context.Context, string, string) (api.SnapshotRef, error) {
				return api.SnapshotRef{Key: "saved", Kind: "final", RetirementID: id, PodUID: "original"}, nil
			}
			step(t, r, key)
			step(t, r, key)
			step(t, r, key)
			if tc.desired == api.DesiredTerminated {
				assertPhase(t, c, key, api.PhaseTerminated)
				return
			}
			if !tc.restart || tc.desired == api.DesiredHibernated {
				s = assertPhase(t, c, key, api.PhaseHibernated)
				if s.Spec.Lifecycle.DesiredState != api.DesiredHibernated {
					t.Fatal(s.Spec.Lifecycle)
				}
				editServer(t, c, key, func(s *api.MinecraftServer) { s.Spec.Lifecycle.DesiredState = api.DesiredRunning })
				step(t, r, key)
			}
			s = assertPhase(t, c, key, api.PhasePending)
			fetch(t, c, key, &pod)
			if pod.UID == "original" || s.Annotations[api.AnnotationShutdownRequested] != "" || s.Status.LastSnapshot.Key != "saved" {
				t.Fatal("replacement", pod.UID, s.Annotations, s.Status.LastSnapshot)
			}
		})
	}
}
