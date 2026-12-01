package agent

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

func TestFinalSaveAndInterruptedRestore(t *testing.T) {
	for _, tc := range []struct {
		name               string
		initialized, prior bool
		kind, world        string
	}{
		{"partial restore", false, true, "restore-unchanged", "original"},
		{"partial first boot", false, false, "restore-unchanged", ""},
		{"retry after JVM crash", true, true, "final", "local changes"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store, memory := testStore(3)
			data := testRoot(t)
			cfg := Config{Snapshot: true, PodUID: "pod-1", Grace: time.Minute, Identity: &pb.ServerIdentity{}}
			service := newLocal(cfg, "localhost", nil)
			run := runtime{cfg: cfg, data: data, store: store, log: testLogger(), metrics: newMetrics(service)}
			id := "retire-1"
			run.saveID.Store(&id)
			var prior snapshotManifest
			if tc.prior {
				testWrite(t, data, "world/level.dat", "original")
				var err error
				prior, err = store.save(t.Context(), data, testInstant)
				if err != nil {
					t.Fatal(err)
				}
			}
			testWrite(t, data, "world/level.dat", "local changes")
			if tc.initialized {
				if err := markInitialized(data); err != nil {
					t.Fatal(err)
				}
			}
			memory.failPut = true
			if err := run.retireBeforeStart(); err == nil {
				t.Fatal("manifest failure ignored")
			}
			if tc.prior {
				latest, err := store.latest(t.Context())
				if err != nil || latest != prior {
					t.Fatal(latest, err)
				}
			}
			memory.failPut = false
			if err := run.retireBeforeStart(); err != nil {
				t.Fatal(err)
			}
			manifest, err := store.latest(t.Context())
			if err != nil {
				t.Fatal(err)
			}
			if manifest.Kind != tc.kind || manifest.PodUID != "pod-1" || manifest.RetirementID != id {
				t.Fatal(manifest)
			}
			if tc.prior && !tc.initialized && manifest.Key != prior.Key {
				t.Fatal("replaced original archive")
			}
			if manifest.Uninitialized != (tc.world == "") {
				t.Fatal(manifest)
			}
			restored := testRoot(t)
			if err := store.restore(t.Context(), restored, manifest); err != nil {
				t.Fatal(err)
			}
			if tc.world == "" {
				assertMissing(t, restored, "world/level.dat")
			} else {
				assertFile(t, restored, "world/level.dat", tc.world)
			}
			if err := run.retireBeforeStart(); err != nil {
				t.Fatal(err)
			}
			again, _ := store.latest(t.Context())
			if manifest != again {
				t.Fatal("retried retirement replaced committed manifest")
			}
		})
	}
}

func TestRecoveryBackupPrecedesPreparation(t *testing.T) {
	data := testRoot(t)
	testWrite(t, data, "world/level.dat", "survived")
	if err := markInitialized(data); err != nil {
		t.Fatal(err)
	}
	store, memory := testStore(3)
	cfg := Config{Snapshot: true, Identity: &pb.ServerIdentity{}, PluginDir: t.TempDir()}
	service := newLocal(cfg, "localhost", nil)
	run := runtime{cfg: cfg, data: data, store: store, log: testLogger(), metrics: newMetrics(service)}
	memory.failPut = true
	if err := run.prepare(t.Context()); err == nil {
		t.Fatal("boot continued without recovery backup")
	}
	assertMissing(t, data, "eula.txt")
	memory.failPut = false
	if err := run.prepare(t.Context()); err != nil {
		t.Fatal(err)
	}
	latest, err := store.latest(t.Context())
	if err != nil || latest.Kind != "periodic" {
		t.Fatal(latest, err)
	}
	restored := testRoot(t)
	if err := store.restore(t.Context(), restored, latest); err != nil {
		t.Fatal(err)
	}
	assertFile(t, restored, "world/level.dat", "survived")
	assertMissing(t, restored, "eula.txt")
}

func TestDrainRequiresClosedPaperHeartbeat(t *testing.T) {
	cfg := Config{Identity: &pb.ServerIdentity{}}
	service := newLocal(cfg, "localhost", nil)
	service.active.Store(true)
	reports := map[string]string{}
	run := runtime{cfg: cfg, service: service, report: annotations{applied: map[string]string{}, log: testLogger(), patch: func(_ context.Context, p map[string]string) error {
		for k, v := range p {
			reports[k] = v
		}
		return nil
	}}}
	service.setRequest(true, "new")
	for _, tc := range []struct {
		closed  bool
		players int
		slots   int32
		ack     string
	}{
		{true, 0, 0, ""}, // First response delivers the new drain.
		{false, 0, 0, ""},
		{true, 1, 0, ""}, // Player admitted before Paper closed.
		{true, 0, 0, "new"},
	} {
		hb := &pb.InstanceHeartbeat{OpenSlots: tc.slots, Players: make([]*pb.PlayerRef, tc.players), Metadata: map[string]string{}}
		if tc.closed {
			hb.Metadata["nexus.drainClosed"] = "true"
		}
		_, err := service.Heartbeat(t.Context(), connect.NewRequest(&pb.HeartbeatRequest{Heartbeat: hb}))
		if err != nil {
			t.Fatal(err)
		}
		run.observe(t.Context())
		if reports[api.AnnotationDrainAck] != tc.ack {
			t.Fatal(reports)
		}
	}
	service.setRequest(false, "")
	response, err := service.Heartbeat(t.Context(), connect.NewRequest(&pb.HeartbeatRequest{Heartbeat: &pb.InstanceHeartbeat{OpenSlots: 12}}))
	if err != nil || response.Msg.DrainRequested || service.event().Heartbeat.OpenSlots != 12 {
		t.Fatal("cancellation did not reopen capacity")
	}
}

func TestCommittedManifestSurvivesFailedAnnotation(t *testing.T) {
	store, _ := testStore(2)
	data := testRoot(t)
	testWrite(t, data, "world/level.dat", "last save")
	m, err := store.saveWithReceipt(t.Context(), data, time.Now(), receipt{"uid", "id", "final"})
	if err != nil {
		t.Fatal(err)
	}
	run := runtime{report: annotations{applied: map[string]string{}, patch: func(context.Context, map[string]string) error { return errors.New("control plane unavailable") }}}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := run.reportFinalSnapshot(ctx, m); err == nil {
		t.Fatal("expected notification failure")
	}
	latest, err := store.latest(t.Context())
	if err != nil || latest != m {
		t.Fatal(latest, err)
	}
	restored := testRoot(t)
	if err := store.restore(t.Context(), restored, latest); err != nil {
		t.Fatal(err)
	}
	assertFile(t, restored, "world/level.dat", "last save")
}

func TestWakeWithMissingManifestCannotCreateBlankWorld(t *testing.T) {
	store, memory := testStore(3)
	cfg := Config{Snapshot: true, RequireSnapshot: true, PodUID: "uid", Grace: time.Minute, Identity: &pb.ServerIdentity{}}
	run := runtime{cfg: cfg, data: testRoot(t), store: store, log: testLogger()}
	if err := run.prepare(t.Context()); !errors.Is(err, errObjectMissing) {
		t.Fatal(err)
	}
	id := "id"
	run.saveID.Store(&id)
	if err := run.retireBeforeStart(); !errors.Is(err, errObjectMissing) {
		t.Fatal(err)
	}
	if len(memory.files) != 0 {
		t.Fatal("created blank snapshot")
	}
}

func TestOperatorManifestReaderUsesOnlyLatestObject(t *testing.T) {
	store, memory := testStore(2)
	m, err := store.saveWithReceipt(t.Context(), testRoot(t), testInstant, receipt{"pod", "retirement", "final"})
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("AWS_ACCESS_KEY_ID", "test-reader")
	t.Setenv("AWS_SECRET_ACCESS_KEY", "test-secret")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.URL.Path != "/worlds/servers/test/latest.json" {
			t.Errorf("unexpected storage request %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
			return
		}
		w.Write(memory.files["worlds/servers/test/latest.json"])
	}))
	defer server.Close()
	read, err := ManifestReader(t.Context(), server.URL, "us-east-1")
	if err != nil {
		t.Fatal(err)
	}
	ref, err := read(t.Context(), "worlds", "servers/test/")
	if err != nil || ref != m.ref() {
		t.Fatal(ref, err)
	}
}

func TestPersistentRecycleWaitsForSaveRequest(t *testing.T) {
	cfg := Config{Snapshot: true, Grace: time.Minute, PodUID: "uid", Identity: &pb.ServerIdentity{}}
	store, _ := testStore(2)
	s := newLocal(cfg, "localhost", nil)
	r := runtime{cfg: cfg, service: s, data: testRoot(t), store: store, log: testLogger(), metrics: newMetrics(s)}
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	var requested bool
	r.report = annotations{log: testLogger(), applied: map[string]string{}, patch: func(_ context.Context, m map[string]string) error {
		if m[api.AnnotationShutdownRequested] == "true" && !requested {
			requested = true
			id := "retirement"
			r.saveID.Store(&id)
			stop()
		}
		return nil
	}}
	p := &fakePaper{exited: make(chan struct{})}
	s.requests <- shutdownRequest{}
	if err := r.supervise(ctx, p, nil); err != nil {
		t.Fatal(err)
	}
	m, err := store.latest(t.Context())
	if err != nil || !requested || m.RetirementID != "retirement" || m.Kind != "final" {
		t.Fatal(m, err)
	}
}
