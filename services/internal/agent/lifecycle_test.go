package agent

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"maps"
	"os"
	"slices"
	"testing"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestHeartbeatAnnotationDebounce(t *testing.T) {
	var patches []map[string]string
	report := annotations{applied: make(map[string]string), patch: func(_ context.Context, fields map[string]string) error {
		patches = append(patches, maps.Clone(fields))
		return nil
	}}
	hb := func(seconds int, state pb.GameState, players int) *pb.ServerHeartbeatEvent {
		return &pb.ServerHeartbeatEvent{At: timestamppb.New(testInstant.Add(time.Duration(seconds) * time.Second)),
			Heartbeat: &pb.InstanceHeartbeat{GameState: state, Players: make([]*pb.PlayerRef, players)}}
	}
	waiting := pb.GameState_GAME_STATE_WAITING
	playing := pb.GameState_GAME_STATE_IN_GAME
	for _, tc := range []struct {
		seconds int
		event   *pb.ServerHeartbeatEvent
		want    map[string]string
	}{
		{0, hb(0, waiting, 1), map[string]string{
			api.AnnotationAgentState: "ready", api.AnnotationPlayers: "1",
			api.AnnotationGameState: "WAITING", api.AnnotationLastActivity: testInstant.Format(time.RFC3339),
		}},
		{1, hb(1, playing, 3), nil},
		{5, hb(5, playing, 3), map[string]string{api.AnnotationPlayers: "3", api.AnnotationGameState: "IN_GAME"}},
		{59, hb(59, playing, 3), nil},
		{60, hb(60, playing, 0), map[string]string{api.AnnotationPlayers: "0"}},
		{61, hb(61, playing, 2), map[string]string{api.AnnotationLastActivity: testInstant.Add(61 * time.Second).Format(time.RFC3339)}},
		{65, hb(65, playing, 2), map[string]string{api.AnnotationPlayers: "2"}},
		{120, hb(120, playing, 2), nil},
	} {
		before := len(patches)
		if err := report.update(context.Background(), "ready", nil, testInstant.Add(time.Duration(tc.seconds)*time.Second), tc.event); err != nil {
			t.Fatal(err)
		}
		var got map[string]string
		if len(patches) != before {
			got = patches[len(patches)-1]
		}
		if !maps.Equal(got, tc.want) {
			t.Fatalf("after %ds, patch = %v, want %v", tc.seconds, got, tc.want)
		}
	}
}

type fakePaper struct {
	steps             []string
	exited            chan struct{}
	flushErr, exitErr error
}

func (p *fakePaper) command(ctx context.Context, command string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	p.steps = append(p.steps, command)
	if command == "stop" {
		close(p.exited)
	}
	return nil
}

func (p *fakePaper) flush(_ context.Context) error {
	p.steps = append(p.steps, "save-all flush")
	return p.flushErr
}

func (p *fakePaper) done() <-chan struct{} { return p.exited }
func (p *fakePaper) err() error            { return p.exitErr }
func (p *fakePaper) signal(signal os.Signal) error {
	p.steps = append(p.steps, signal.String())
	return nil
}

func testLogger() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func TestShutdownSequencesPaperAndSnapshot(t *testing.T) {
	for _, tc := range []struct {
		name              string
		snapshot, recycle bool
		flushErr, exitErr error
		phases            []string
	}{
		{"hibernation", true, false, nil, nil, []string{"draining", "stopping", "uploading", "stopped"}},
		{"recycle", false, true, nil, nil, []string{"draining", "stopping", "stopped"}},
		{"missing flush acknowledgment", true, false, errors.New("console timeout"), nil, []string{"draining", "stopping", "uploading", "stopped"}},
		{"unclean JVM exit", true, false, nil, errors.New("Java crashed"), []string{"draining", "stopping", "stopped"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store, memory := testStore(2)
			data := testRoot(t)
			testWrite(t, data, "world/level.dat", "world bytes")
			cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test"}, Snapshot: tc.snapshot, Grace: 30 * time.Second}
			logger := testLogger()
			service := newLocal(cfg, "127.0.0.1", nil)
			paper := &fakePaper{exited: make(chan struct{}), flushErr: tc.flushErr, exitErr: tc.exitErr}
			var patches []map[string]string
			run := runtime{cfg: cfg, data: data, store: store, service: service, metrics: newMetrics(service), log: logger,
				report: annotations{log: logger, applied: make(map[string]string), patch: func(_ context.Context, fields map[string]string) error {
					patches = append(patches, maps.Clone(fields))
					if fields[api.AnnotationAgentState] == "uploading" {
						select {
						case <-paper.done():
						default:
							t.Error("uploading before Java stopped")
						}
					}
					return nil
				}}}
			err := run.shutdown(paper, nil, tc.recycle)
			if !errors.Is(err, tc.exitErr) {
				t.Fatalf("shutdown error = %v, want %v", err, tc.exitErr)
			}
			if !slices.Equal(paper.steps, []string{"save-all flush", "stop"}) {
				t.Fatalf("Paper commands = %v", paper.steps)
			}
			if len(patches) != len(tc.phases) {
				t.Fatalf("got patches %+v, want lifecycle %v", patches, tc.phases)
			}
			for index, phase := range tc.phases {
				if patches[index][api.AnnotationAgentState] != phase {
					t.Fatalf("patch %d = %v, want %s", index, patches[index], phase)
				}
			}
			if got := patches[0][api.AnnotationShutdownRequested] == "true"; got != tc.recycle {
				t.Fatalf("recycle annotation = %v, want %v", got, tc.recycle)
			}
			if !tc.snapshot || tc.exitErr != nil {
				if len(memory.files) != 0 {
					t.Fatal("uploaded a snapshot without a clean snapshot-mode stop")
				}
				return
			}
			var ref api.SnapshotRef
			if err := json.Unmarshal([]byte(patches[len(patches)-1][api.AnnotationLastSnapshot]), &ref); err != nil {
				t.Fatal(err)
			}
			manifest, err := store.latest(context.Background())
			if err != nil || manifest.Key != ref.Key || manifest.SHA256 != ref.SHA256 || ref.SizeBytes != manifest.Size {
				t.Fatalf("manifest = %+v, %v, annotation = %+v", manifest, err, ref)
			}
		})
	}
}

func TestPeriodicBackupResumesSaving(t *testing.T) {
	for _, tc := range []struct {
		name                    string
		failFlush, cancelUpload bool
		want                    []string
	}{
		{"success", false, false, []string{"save-off", "save-all flush", "upload", "save-on"}},
		{"flush error", true, false, []string{"save-off", "save-all flush", "save-on"}},
		{"upload canceled", false, true, []string{"save-off", "save-all flush", "upload", "save-on"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			paper := &fakePaper{exited: make(chan struct{})}
			if tc.failFlush {
				paper.flushErr = errors.New("save command did not complete")
			}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			err := backupPaper(ctx, paper, func(ctx context.Context) error {
				paper.steps = append(paper.steps, "upload")
				if tc.cancelUpload {
					cancel()
				}
				return ctx.Err()
			})
			if (err != nil) != (tc.failFlush || tc.cancelUpload) || !slices.Equal(paper.steps, tc.want) {
				t.Fatalf("commands = %v, error = %v, want %v", paper.steps, err, tc.want)
			}
		})
	}
}

func TestPaperProcessFlushesRealPipe(t *testing.T) {
	dir := t.TempDir()
	paper, err := startPaper(Config{DataDir: dir, Identity: &pb.ServerIdentity{}}, []string{"/bin/sh", "-c", `
while IFS= read -r command; do
    printf '%s\n' "$command" >> commands
    case "$command" in
        'save-all flush') printf '[10:58:36 INFO]: System chat: Saved the game\n' ;;
        stop) exit 0 ;;
    esac
done
`}, false)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { killPaper(paper) })
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := stopPaper(ctx, paper, func(err error) { t.Error(err) }); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	assertFile(t, root, "commands", "save-all flush\nstop\n")
}
