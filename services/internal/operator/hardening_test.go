package operator

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/tools/events"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestExplicitZeroOverrides(t *testing.T) {
	for _, tc := range []struct {
		name, overrides    string
		backup, idle, life int32
	}{
		{"omitted", "{}", 73, 11, 12},
		{"explicit zero", `{"persistence":{"backupIntervalSeconds":0},"lifecycle":{"maxLifetimeSeconds":0,"idleTimeoutSeconds":0}}`, 0, 0, 0},
		{"explicit positive", `{"persistence":{"backupIntervalSeconds":23},"lifecycle":{"maxLifetimeSeconds":6,"idleTimeoutSeconds":9}}`, 23, 9, 6},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, tpl := objects()
			tpl.Spec.Kind = api.KindPersistent
			tpl.Spec.Persistence.Mode = api.PersistenceSnapshot
			tpl.Spec.Persistence.BackupIntervalSeconds = 73
			tpl.Spec.Lifecycle.IdleTimeoutSeconds = 11
			tpl.Spec.Lifecycle.MaxLifetimeSeconds = 12
			if err := json.Unmarshal([]byte(tc.overrides), &s.Spec); err != nil {
				t.Fatal(err)
			}
			c := fakeAPI(t, s, tpl, writerSecret(s))
			key := client.ObjectKeyFromObject(s)
			step(t, &ServerReconciler{Client: c, PodConfig: testConfig}, key)
			var p core.Pod
			fetch(t, c, key, &p)
			for k, v := range map[string]int32{"NEXUS_IDLE_TIMEOUT_SECONDS": tc.idle, "NEXUS_MAX_LIFETIME_SECONDS": tc.life, "NEXUS_BACKUP_INTERVAL_SECONDS": tc.backup} {
				found := false
				for _, e := range p.Spec.Containers[0].Env {
					if e.Name == k {
						found = true
						if e.Value != envInt(v) {
							t.Fatalf("%s=%s, want %d", k, e.Value, v)
						}
					}
				}
				if !found {
					t.Fatal("missing", k)
				}
			}
		})
	}
	s, tpl := objects()
	tpl.Spec.Kind = api.KindPersistent
	tpl.Spec.Persistence.Mode = api.PersistenceSnapshot
	if resolve(s, tpl).Persistence.BackupIntervalSeconds != 900 {
		t.Fatal("missing default backup")
	}
	if err := json.Unmarshal([]byte(`{"mode":"Snapshot","backupIntervalSeconds":0}`), &tpl.Spec.Persistence); err != nil {
		t.Fatal(err)
	}
	if resolve(s, tpl).Persistence.BackupIntervalSeconds != 0 {
		t.Fatal("explicit template zero discarded")
	}
}

func TestCredentialIssuanceWait(t *testing.T) {
	for _, snapshot := range []bool{false, true} {
		s, tpl := objects()
		if snapshot {
			s.Spec.Kind = api.KindPersistent
			s.Spec.Persistence.Mode = api.PersistenceSnapshot
		}
		c := fakeAPI(t, s, tpl)
		now := time.Unix(5000, 0)
		cfg := testConfig
		cfg.CredentialWait = time.Minute
		events := events.NewFakeRecorder(10)
		r := &ServerReconciler{Client: c, PodConfig: cfg, Events: events, Now: func() time.Time { return now }}
		key := client.ObjectKeyFromObject(s)
		for _, advance := range []time.Duration{0, 59 * time.Second} {
			now = now.Add(advance)
			if res := step(t, r, key); res.RequeueAfter == 0 {
				t.Fatal("no retry while waiting")
			}
			cr := assertPhase(t, c, key, api.PhasePending)
			if !meta.IsStatusConditionFalse(cr.Status.Conditions, "CredentialsReady") {
				t.Fatal(cr.Status)
			}
			if !kerrors.IsNotFound(c.Get(t.Context(), key, &core.Pod{})) {
				t.Fatal("started with credentials missing")
			}
		}
		now = now.Add(time.Second)
		step(t, r, key)
		if snapshot {
			if !kerrors.IsNotFound(c.Get(t.Context(), key, &core.Pod{})) {
				t.Fatal("snapshot booted on timeout")
			}
			if err := c.Create(t.Context(), writerSecret(s)); err != nil {
				t.Fatal(err)
			}
			step(t, r, key)
		} else {
			warned := false
			for len(events.Events) > 0 {
				if strings.Contains(<-events.Events, "Warning ControlTokenMissing") {
					warned = true
				}
			}
			if !warned {
				t.Fatal("missing lobby token warning")
			}
		}
		var p core.Pod
		fetch(t, c, key, &p)
		for _, e := range p.Spec.Containers[0].Env {
			if !snapshot && (strings.Contains(e.Name, "AWS_") || e.Name == "NEXUS_TOKEN") {
				t.Fatal("lobby without S3 files received storage credentials")
			}
		}
	}
}

func TestFleetRejectsInvalidPersistence(t *testing.T) {
	for _, tc := range []struct {
		kind api.ServerKind
		mode api.PersistenceMode
	}{
		{api.KindPersistent, api.PersistenceSnapshot}, {api.KindPersistent, api.PersistenceEphemeral}, {api.KindMinigame, api.PersistenceSnapshot},
	} {
		f := fleet()
		_, tpl := objects()
		tpl.Spec.Kind = tc.kind
		tpl.Spec.Persistence.Mode = tc.mode
		c := fakeAPI(t, f, tpl)
		recorder := events.NewFakeRecorder(2)
		key := client.ObjectKeyFromObject(f)
		step(t, &FleetReconciler{Client: c, Events: recorder}, key)
		fetch(t, c, key, f)
		if !meta.IsStatusConditionFalse(f.Status.Conditions, "Valid") {
			t.Fatal(f.Status)
		}
		select {
		case event := <-recorder.Events:
			if !strings.Contains(event, "Warning InvalidFleet") {
				t.Fatal(event)
			}
		default:
			t.Fatal("missing rejection event")
		}
		members := &api.MinecraftServerList{}
		if err := c.List(t.Context(), members); err != nil || len(members.Items) != 0 {
			t.Fatal(err, members.Items)
		}
	}
}

func TestSnapshotCrashNeverDeletesPod(t *testing.T) {
	for _, crash := range []string{"CrashLoopBackOff", "Evicted"} {
		s, tpl := objects()
		s.Spec.Kind = api.KindPersistent
		s.Spec.Persistence.Mode = api.PersistenceSnapshot
		c := fakeAPI(t, s, tpl, writerSecret(s))
		key := client.ObjectKeyFromObject(s)
		now := time.Unix(5000, 0)
		r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
		step(t, r, key)
		p := &core.Pod{}
		fetch(t, c, key, p)
		if crash == "Evicted" {
			p.Status.Phase = core.PodFailed
			p.Status.Reason = crash
		} else {
			p.Status.ContainerStatuses = []core.ContainerStatus{{State: core.ContainerState{Waiting: &core.ContainerStateWaiting{Reason: crash}}}}
		}
		if err := c.Status().Update(t.Context(), p); err != nil {
			t.Fatal(err)
		}
		for range 3 {
			now = now.Add(time.Hour)
			step(t, r, key)
			assertPhase(t, c, key, api.PhaseFailed)
			fetch(t, c, key, p)
			if p.DeletionTimestamp != nil {
				t.Fatal("snapshot volume discarded")
			}
		}
	}
}

func TestScaleDownRequiresCurrentEmptyDrain(t *testing.T) {
	for _, latePlayer := range []bool{true, false} {
		s, tpl := objects()
		c := fakeAPI(t, s, tpl)
		now := time.Unix(9000, 0)
		r := &ServerReconciler{Client: c, PodConfig: testConfig, Now: func() time.Time { return now }}
		key := client.ObjectKeyFromObject(s)
		step(t, r, key)
		editServer(t, c, key, func(s *api.MinecraftServer) {
			s.Spec.Lifecycle.DesiredState = api.DesiredTerminated
			s.Annotations[fleetScaleDown] = "true"
			s.Annotations[api.AnnotationPlayers] = "0"
		})
		step(t, r, key)
		now = now.Add(time.Minute)
		editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationDrainAck] = "previous-drain" })
		step(t, r, key)
		cr := assertPhase(t, c, key, api.PhaseDraining)
		fetch(t, c, key, &core.Pod{})
		editServer(t, c, key, func(s *api.MinecraftServer) {
			if latePlayer {
				s.Annotations[api.AnnotationPlayers] = "1"
			} else {
				s.Annotations[api.AnnotationDrainAck] = cr.Annotations[api.AnnotationRetirementID]
			}
		})
		step(t, r, key)
		if latePlayer {
			fetch(t, c, key, &core.Pod{})
			fetch(t, c, key, cr)
			if cr.Spec.Lifecycle.DesiredState != api.DesiredRunning || cr.Annotations[api.AnnotationDrainRequested] != "" {
				t.Fatal(cr.Annotations)
			}
		} else if !kerrors.IsNotFound(c.Get(t.Context(), key, &core.Pod{})) {
			t.Fatal("acknowledged empty pod retained")
		}
	}
}

func TestDriftDefersThenForceOverrides(t *testing.T) {
	for _, tc := range []struct{ state, count string }{{"IN_GAME", "0"}, {"STARTING", "0"}, {"WAITING", "1"}} {
		s, tpl := objects()
		s.Spec.Kind = api.KindCustomGame
		c := fakeAPI(t, s, tpl)
		key := client.ObjectKeyFromObject(s)
		r := &ServerReconciler{Client: c, PodConfig: testConfig}
		step(t, r, key)
		editServer(t, c, key, func(s *api.MinecraftServer) {
			s.Spec.Image = "updated"
			s.Annotations[api.AnnotationGameState] = tc.state
			s.Annotations[api.AnnotationPlayers] = tc.count
		})
		step(t, r, key)
		fetch(t, c, key, s)
		if s.Annotations[retirementKey] != "" {
			t.Fatal(s.Annotations)
		}
		editServer(t, c, key, func(s *api.MinecraftServer) { s.Annotations[api.AnnotationForceUpdate] = "true" })
		step(t, r, key)
		fetch(t, c, key, s)
		if s.Annotations[retirementKey] == "" {
			t.Fatal("force ignored")
		}
	}
}

func TestExistingLobbySecretStartsImmediately(t *testing.T) {
	s, tpl := objects()
	secret := &core.Secret{ObjectMeta: metav1.ObjectMeta{Name: "nexus-token-" + s.Name, Namespace: s.Namespace}, Data: map[string][]byte{"NEXUS_TOKEN": []byte("issued")}}
	c := fakeAPI(t, s, tpl, secret)
	cfg := testConfig
	cfg.CredentialWait = time.Hour
	key := client.ObjectKeyFromObject(s)
	step(t, &ServerReconciler{Client: c, PodConfig: cfg}, key)
	fetch(t, c, key, &core.Pod{})
}

func TestMissingPodWaitsForManifestBeforeWake(t *testing.T) {
	for _, kind := range []string{"final", "restore-unchanged"} {
		s, tpl := objects()
		s.Spec.Kind = api.KindPersistent
		s.Spec.Persistence.Mode = api.PersistenceSnapshot
		s.Spec.Lifecycle.DesiredState = api.DesiredRunning
		r := retirement{Snapshot: true, ID: "current", PodUID: "pod-1", Bucket: "worlds", Prefix: "servers/" + s.Name}
		record, err := json.Marshal(r)
		if err != nil {
			t.Fatal(err)
		}
		s.Annotations = map[string]string{retirementKey: string(record), api.AnnotationLastSnapshot: `{"key":"late-periodic"}`}
		c := fakeAPI(t, s, tpl, writerSecret(s))
		key := client.ObjectKeyFromObject(s)
		reconciler := &ServerReconciler{Client: c, PodConfig: testConfig, Manifest: func(context.Context, string, string) (api.SnapshotRef, error) {
			return api.SnapshotRef{}, errors.New("offline")
		}}
		if step(t, reconciler, key).RequeueAfter <= 0 {
			t.Fatal("no retry on store outage")
		}
		assertPhase(t, c, key, api.PhaseFailed)
		if !kerrors.IsNotFound(c.Get(t.Context(), key, &core.Pod{})) {
			t.Fatal("woke before receipt")
		}
		reconciler.Manifest = func(context.Context, string, string) (api.SnapshotRef, error) {
			return api.SnapshotRef{Kind: kind, Key: "original-or-final", PodUID: "pod-1", RetirementID: "current"}, nil
		}
		step(t, reconciler, key)
		step(t, reconciler, key)
		fetch(t, c, key, &core.Pod{})
		cr := assertPhase(t, c, key, api.PhasePending)
		if cr.Status.LastSnapshot.Kind != kind {
			t.Fatal(cr.Status.LastSnapshot)
		}
	}
}
