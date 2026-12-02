package agent

import (
	"archive/zip"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestHostingPluginChecksum(t *testing.T) {
	artifact := []byte("curated artifact")
	hash := sha256.Sum256(artifact)
	host := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(artifact)
	}))
	defer host.Close()
	stage := testRoot(t)
	release := &pb.HostedPluginRelease{SourceUrl: host.URL, Sha256: hex.EncodeToString(hash[:])}
	if err := fetchHostedPlugin(t.Context(), host.Client(), stage, "verified", release); err != nil {
		t.Fatal(err)
	}
	assertFile(t, stage, "verified", string(artifact))
	release.Sha256 = strings.Repeat("a", 64)
	if err := fetchHostedPlugin(t.Context(), host.Client(), stage, "bad", release); err == nil || !strings.Contains(err.Error(), "SHA-256") {
		t.Fatalf("mismatched artifact result = %v", err)
	}
	if _, err := stage.Lstat("bad"); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("untrusted file left behind: %v", err)
	}
	for _, url := range []string{"http://cdn.modrinth.com/data/a.jar", "https://cdn.modrinth.com.evil.test/data/a.jar", "https://cdn.modrinth.com/data/a.jar?redirect=internal"} {
		if approvedPluginSource(url) {
			t.Fatalf("accepted source %q", url)
		}
	}
}

type importEntry struct {
	path string
	mode fs.FileMode
	data []byte
}

func worldZIP(t *testing.T, entries []importEntry) []byte {
	t.Helper()
	var out bytes.Buffer
	z := zip.NewWriter(&out)
	for _, e := range entries {
		header := &zip.FileHeader{Name: e.path, Method: zip.Deflate}
		header.SetMode(e.mode)
		w, err := z.CreateHeader(header)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write(e.data); err != nil {
			t.Fatal(err)
		}
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return out.Bytes()
}

func TestHostingWorldArchive(t *testing.T) {
	var data bytes.Buffer
	gz := gzip.NewWriter(&data)
	_, _ = gz.Write([]byte{10, 0, 0, 10, 0, 4, 'D', 'a', 't', 'a', 0, 0})
	if err := gz.Close(); err != nil {
		t.Fatal(err)
	}
	level := importEntry{"save/level.dat", 0600, data.Bytes()}
	for _, tc := range []struct {
		name  string
		files []importEntry
		limit int64
		ok    bool
	}{
		{"vanilla", []importEntry{level, {"save/dimensions/minecraft/the_nether/region/r.-3.1.mca", 0600, []byte("region")}, {"save/plugins/bad.jar", 0600, []byte("ignored")}}, 1024, true},
		{"zip slip", []importEntry{level, {"save/../outside", 0600, []byte("x")}}, 1024, false},
		{"symlink", []importEntry{level, {"save/region/r.1.1.mca", fs.ModeSymlink | 0777, []byte("/etc/passwd")}}, 1024, false},
		{"expanded size", []importEntry{level, {"save/region/r.1.1.mca", 0600, make([]byte, 1024)}}, 1024, false},
		{"missing level", []importEntry{{"save/region/r.1.1.mca", 0600, nil}}, 1024, false},
		{"duplicate level", []importEntry{level, level}, 1024, false},
		{"bad level", []importEntry{{"level.dat", 0600, []byte("bad")}}, 1024, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			stage := testRoot(t)
			raw := worldZIP(t, tc.files)
			err := extractWorldUpload(t.Context(), bytes.NewReader(raw), stage, int64(len(raw)), tc.limit)
			if tc.ok {
				if err != nil {
					t.Fatal(err)
				}
				assertFile(t, stage, "dimensions/minecraft/the_nether/region/r.-3.1.mca", "region")
				if _, err := stage.Lstat("plugins"); !errors.Is(err, fs.ErrNotExist) {
					t.Fatalf("imported non-world payload: %v", err)
				}
			} else if !errors.Is(err, errInvalidWorldUpload) {
				t.Fatalf("unsafe upload result = %v", err)
			}
		})
	}
}

func TestHostingConsoleRedactionAndPaging(t *testing.T) {
	t.Setenv("NEXUS_VELOCITY_SECRET", "actual-secret-value")
	console := newWorldConsole()
	for _, line := range []string{
		"Password: database123", "Authorization: Bearer something", "https://internal.test/get?signature=secret",
		"actual-secret-value", "access_key=concealed", "\x1b[36mTOK\x1b[1mEN=fragmented",
		strings.Repeat("x", 2100), "Legitimate event",
	} {
		console.append(line)
	}
	tail := console.read("")
	for _, line := range tail.Lines[:len(tail.Lines)-1] {
		if line != "[redacted]" {
			t.Errorf("exposed log line: %q", line)
		}
	}
	if tail.Lines[7] != "Legitimate event" {
		t.Fatal(tail.Lines)
	}
	console.append("the next log line")
	if next := console.read(tail.Cursor); len(next.Lines) != 1 || next.Lines[0] != "the next log line" {
		t.Fatalf("cursor did not advance: %v", next)
	}
	for _, command := range []string{"op someone", "execute run op somebody", "minecraft:list", "say ok\nstop", "time set -1"} {
		if consoleSafe.MatchString(command) {
			t.Errorf("agent allowed %q", command)
		}
	}
}

func TestHostingSnapshotRetentionKeepsPins(t *testing.T) {
	s, store := testStore(1)
	s.recordHistory = true
	root := testRoot(t)
	testWrite(t, root, "world/region/example", "world bytes")
	now := time.Now()
	first, err := s.save(t.Context(), root, now)
	if err != nil {
		t.Fatal(err)
	}
	body, err := json.Marshal(first)
	if err != nil {
		t.Fatal(err)
	}
	store.files["worlds/servers/test/points/rollback.json"] = body
	other, err := s.save(t.Context(), root, now.Add(time.Second))
	if err != nil {
		t.Fatal(err)
	}
	latest, err := s.saveWithActivation(t.Context(), root, now.Add(2*time.Second), receipt{Kind: "periodic"}, "job")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.prune(t.Context(), latest.Key); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{first.Key, first.Key + ".json", latest.Key, latest.Key + ".json"} {
		if _, exists := store.files["worlds/"+key]; !exists {
			t.Errorf("retention removed %s", key)
		}
	}
	for _, key := range []string{other.Key, other.Key + ".json"} {
		if _, exists := store.files["worlds/"+key]; exists {
			t.Errorf("retention left %s", key)
		}
	}
	m, err := s.latest(t.Context())
	if err != nil || m.HostingOperation != "job" {
		t.Fatalf("activation receipt = %#v, %v", m, err)
	}
}

func TestHostedRestoreReplacesOfflineData(t *testing.T) {
	ctx := t.Context()
	storage, _ := testStore(5)
	storage.recordHistory = true
	oldData := testRoot(t)
	newData := testRoot(t)
	testWrite(t, oldData, "world/version", "selected")
	testWrite(t, newData, "world/version", "current")
	testWrite(t, newData, "world/current-only", "removed on restore")
	now := time.Now()
	target, err := storage.save(ctx, oldData, now)
	if err != nil {
		t.Fatal(err)
	}
	current, err := storage.save(ctx, newData, now.Add(time.Second))
	if err != nil {
		t.Fatal(err)
	}
	report := &pb.ReportHostingBootRequest{}
	r := runtime{data: newData, store: storage, hosting: &hostingBootClient{report: report}}
	operation := &pb.HostingActivation{
		JobId: uuid.NewString(),
		Snapshot: &pb.HostingSnapshotRef{
			Key: target.Key, SizeBytes: target.Size, Sha256: target.SHA256, CreatedAt: timestamppb.New(target.CreatedAt),
		},
	}
	applied, err := r.prepareHostedActivation(ctx, operation, current)
	if err != nil || !applied || report.ActivationFailed {
		t.Fatalf("applied = %v, report = %v, error = %v", applied, report, err)
	}
	assertFile(t, newData, "world/version", "selected")
	if _, err := newData.Stat("world/current-only"); !errors.Is(err, fs.ErrNotExist) {
		t.Fatal("previous-only data survived replacement")
	}
	latest, err := storage.latest(ctx)
	if err != nil || latest.Key != current.Key {
		t.Fatal("offline staging altered the current committed manifest")
	}
	committed, err := storage.saveWithActivation(ctx, newData, now.Add(2*time.Second), receipt{}, operation.JobId)
	if err != nil {
		t.Fatal(err)
	}
	applied, err = r.prepareHostedActivation(ctx, operation, committed)
	if err != nil || applied {
		t.Fatalf("committed restore was replayed: %v, %v", applied, err)
	}
}
