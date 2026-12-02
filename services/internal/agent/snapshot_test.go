package agent

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"errors"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/klauspost/compress/zstd"
)

type memoryStore struct {
	files   map[string][]byte
	failPut bool
}

func (s *memoryStore) get(_ context.Context, bucket, key string) (io.ReadCloser, error) {
	if data, ok := s.files[bucket+"/"+key]; ok {
		return io.NopCloser(bytes.NewReader(data)), nil
	}
	return nil, errObjectMissing
}

func (s *memoryStore) upload(_ context.Context, bucket, key string, input io.Reader) error {
	data, err := io.ReadAll(input)
	if err != nil {
		return err
	}
	s.files[bucket+"/"+key] = data
	return nil
}

func (s *memoryStore) put(_ context.Context, bucket, key string, data []byte) error {
	if s.failPut {
		return errors.New("manifest write failed")
	}
	s.files[bucket+"/"+key] = bytes.Clone(data)
	return nil
}

func (s *memoryStore) list(_ context.Context, bucket, prefix string) ([]string, error) {
	var keys []string
	for key := range s.files {
		if relative, ok := strings.CutPrefix(key, bucket+"/"); ok && strings.HasPrefix(relative, prefix) {
			keys = append(keys, relative)
		}
	}
	return keys, nil
}

func (s *memoryStore) delete(_ context.Context, bucket, key string) error {
	delete(s.files, bucket+"/"+key)
	return nil
}

func testStore(retain int) (snapshots, *memoryStore) {
	store := &memoryStore{files: make(map[string][]byte)}
	return snapshots{store: store, bucket: "worlds", prefix: "servers/test", retain: retain}, store
}

func testRoot(t *testing.T) *os.Root {
	t.Helper()
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { root.Close() })
	return root
}

func testWrite(t *testing.T, root *os.Root, name, content string) {
	t.Helper()
	if err := root.MkdirAll(path.Dir(name), 0750); err != nil {
		t.Fatal(err)
	}
	if err := root.WriteFile(name, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
}

func assertFile(t *testing.T, root *os.Root, name, want string) {
	t.Helper()
	raw, err := root.ReadFile(name)
	if err != nil || string(raw) != want {
		t.Fatalf("%s: got %q (%v), want %q", name, raw, err, want)
	}
}

func assertMissing(t *testing.T, root *os.Root, name string) {
	t.Helper()
	if _, err := root.Lstat(name); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("%s exists or lookup failed: %v", name, err)
	}
}

var testInstant = time.Date(2026, 11, 2, 16, 0, 0, 0, time.UTC)

func TestSnapshotRoundTrip(t *testing.T) {
	ctx := context.Background()
	source, target := testRoot(t), testRoot(t)
	excluded := []string{"world/session.lock", "plugins/game.jar", "plugins/.paper-remapped/game.jar", "plugins/update/metadata.yml",
		"plugins/game/nested.JAR", "logs/latest.log",
		"cache/server.jar", "libraries/distribution.jar", "crash-reports/crash.txt", "versions/paper.jar", initialized}
	for _, name := range excluded {
		testWrite(t, source, name, "runtime cache")
	}
	testWrite(t, source, "world/region/r.0.0.mca", "world")
	testWrite(t, source, "plugins/game/state.yml", "score: 12\n")
	testWrite(t, source, paperGlobal, "proxies:\n  velocity:\n    secret: do-not-upload\nother: keep\n")
	if err := source.Symlink("world", "world-link"); err != nil {
		t.Fatal(err)
	}
	store, memory := testStore(2)
	want, err := store.save(ctx, source, testInstant)
	if err != nil {
		t.Fatal(err)
	}
	got, err := store.latest(ctx)
	if err != nil || got != want || !validSHA(got.SHA256) || got.Size != int64(len(memory.files["worlds/"+got.Key])) {
		t.Fatalf("latest = %+v, %v, want %+v", got, err, want)
	}
	archive := testRoot(t)
	decoder, err := zstd.NewReader(bytes.NewReader(memory.files["worlds/"+got.Key]))
	if err != nil {
		t.Fatal(err)
	}
	defer decoder.Close()
	if err := extractTar(decoder, archive, nil); err != nil {
		t.Fatal(err)
	}
	if err := store.restore(ctx, target, got); err != nil {
		t.Fatal(err)
	}
	assertFile(t, target, "world/region/r.0.0.mca", "world")
	assertFile(t, target, "plugins/game/state.yml", "score: 12\n")
	assertFile(t, target, paperGlobal, "proxies:\n  velocity:\n    secret: \"\"\nother: keep\n")
	for _, name := range append(excluded, "world-link") {
		assertMissing(t, archive, name)
		assertMissing(t, target, name)
	}

	for _, invalid := range []struct {
		name   string
		mutate func(*snapshotManifest)
	}{
		{"checksum mismatch", func(m *snapshotManifest) { m.SHA256 = strings.Repeat("a", 64) }},
		{"size mismatch", func(m *snapshotManifest) { m.Size++ }},
		{"foreign key", func(m *snapshotManifest) { m.Key = strings.Replace(m.Key, "servers/test/", "servers/other/", 1) }},
	} {
		t.Run(invalid.name, func(t *testing.T) {
			manifest := got
			invalid.mutate(&manifest)
			testWrite(t, target, "world/region/r.0.0.mca", "original world")
			if err := store.restore(ctx, target, manifest); err == nil {
				t.Fatal("restored invalid snapshot")
			}
			assertFile(t, target, "world/region/r.0.0.mca", "original world")
		})
	}
}

func TestSnapshotRetention(t *testing.T) {
	for _, retain := range []int{1, 2, 5} {
		t.Run(strconv.Itoa(retain), func(t *testing.T) {
			ctx := context.Background()
			root := testRoot(t)
			store, memory := testStore(retain)
			// A later upload with an older wall clock must retain the new latest key.
			var results []snapshotManifest
			for _, offset := range []time.Duration{3, 2, 1, 0} {
				manifest, err := store.save(ctx, root, testInstant.Add(offset*time.Second))
				if err != nil {
					t.Fatal(err)
				}
				results = append(results, manifest)
			}
			unrelated := "worlds/servers/test/snapshots/readme.txt"
			memory.files[unrelated] = []byte("retain this")
			memory.files["worlds/servers/another/snapshots/elsewhere"] = []byte("retain this")
			if err := store.prune(ctx, results[3].Key); err != nil {
				t.Fatal(err)
			}
			for i, manifest := range results {
				_, exists := memory.files["worlds/"+manifest.Key]
				if want := i < retain-1 || i == 3; exists != want {
					t.Fatalf("%s exists = %v, want %v", manifest.Key, exists, want)
				}
			}
			if _, ok := memory.files[unrelated]; !ok {
				t.Fatal("pruned unknown object")
			}
		})
	}
}

func TestManifestIsCommittedOnlyAfterSuccessfulUpload(t *testing.T) {
	ctx := context.Background()
	root := testRoot(t)
	store, memory := testStore(2)
	first, err := store.save(ctx, root, testInstant)
	if err != nil {
		t.Fatal(err)
	}
	memory.failPut = true
	if _, err := store.save(ctx, root, testInstant.Add(time.Second)); err == nil {
		t.Fatal("manifest update unexpectedly succeeded")
	}
	latest, err := store.latest(ctx)
	if err != nil || latest != first {
		t.Fatalf("latest = %+v, %v, want %+v", latest, err, first)
	}
}

func TestUnsafeTarEntriesNeverReachData(t *testing.T) {
	ctx := context.Background()
	for _, tc := range []struct {
		name  string
		entry tar.Header
	}{
		{"parent traversal", tar.Header{Name: "../escaped", Typeflag: tar.TypeReg}},
		{"inner traversal", tar.Header{Name: "world/../../escaped", Typeflag: tar.TypeReg}},
		{"absolute path", tar.Header{Name: "/escaped", Typeflag: tar.TypeReg}},
		{"Windows path", tar.Header{Name: "C:\\escaped", Typeflag: tar.TypeReg}},
		{"symbolic link", tar.Header{Name: "world/link", Typeflag: tar.TypeSymlink, Linkname: "/outside"}},
		{"hard link", tar.Header{Name: "world/link", Typeflag: tar.TypeLink, Linkname: "/outside"}},
		{"FIFO", tar.Header{Name: "world/pipe", Typeflag: tar.TypeFifo}},
		{"reserved path", tar.Header{Name: initialized, Typeflag: tar.TypeReg}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := testRoot(t)
			body := tarBytes(t, tc.entry)
			if err := stageArchive(ctx, root, ".", func(stage *os.Root) error {
				return extractTar(bytes.NewReader(body), stage, nil)
			}); err == nil {
				t.Fatal("accepted unsafe tar entry")
			}
			assertMissing(t, root, "safe.txt")
			assertMissing(t, root, "escaped")
		})
	}
	t.Run("pre-existing symlink destination", func(t *testing.T) {
		root, other := testRoot(t), testRoot(t)
		if err := root.Symlink(other.Name(), "world"); err != nil {
			t.Fatal(err)
		}
		body := tarBytes(t, tar.Header{Name: "world/escaped", Typeflag: tar.TypeReg})
		if err := stageArchive(ctx, root, ".", func(stage *os.Root) error {
			return extractTar(bytes.NewReader(body), stage, nil)
		}); err == nil {
			t.Fatal("accepted symlink staging destination")
		}
		assertMissing(t, other, "escaped")
	})
}

func tarBytes(t *testing.T, entry tar.Header) []byte {
	t.Helper()
	var buf bytes.Buffer
	w := tar.NewWriter(&buf)
	for _, header := range []tar.Header{{Name: "safe.txt", Typeflag: tar.TypeReg, Mode: 0600}, entry} {
		if err := w.WriteHeader(&header); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestMountedAndS3TemplateFiles(t *testing.T) {
	ctx := context.Background()
	_, store := testStore(2)
	root, mounts := testRoot(t), testRoot(t)
	testWrite(t, root, "world/custom.txt", "user changes")
	testWrite(t, mounts, "nexus-map/..data/bootstrap.yml", "bootstrap")
	if err := mounts.Symlink("..data/bootstrap.yml", "nexus-map/bootstrap.yml"); err != nil {
		t.Fatal(err)
	}
	store.files["templates/map.tar.gz"] = gzipTar(t)
	store.files["templates/map.zip"] = zipBytes(t, "layout/zip.txt")
	zstdWriter, err := zstd.NewWriter(nil)
	if err != nil {
		t.Fatal(err)
	}
	defer zstdWriter.Close()
	store.files["templates/map.tar.zst"] = zstdWriter.EncodeAll(tarBytes(t, tar.Header{Name: "map.txt"}), nil)
	templates := []api.TemplateFile{
		{Source: "configmap://nexus-map/bootstrap.yml", Path: "config/bootstrap.yml"},
		{Source: filepath.Join(mounts.Name(), "nexus-map", "bootstrap.yml"), Path: "world/custom.txt", InitialOnly: true},
		{Source: "s3://templates/map.tar.gz", Path: "world/gzip"},
		{Source: "s3://templates/map.zip", Path: "world/zip"},
		{Source: "s3://templates/map.tar.zst", Path: "world/zstd"},
	}
	if err := applyTemplates(ctx, root, store, mounts.Name(), templates, true); err != nil {
		t.Fatal(err)
	}
	assertFile(t, root, "config/bootstrap.yml", "bootstrap")
	assertFile(t, root, "world/custom.txt", "user changes")
	assertFile(t, root, "world/gzip/gzip.txt", "")
	assertFile(t, root, "world/zip/layout/zip.txt", "zip")
	assertFile(t, root, "world/zstd/map.txt", "")

	if err := applyTemplates(ctx, root, store, mounts.Name(), templates[1:2], false); err != nil {
		t.Fatal(err)
	}
	assertFile(t, root, "world/custom.txt", "bootstrap")

	store.files["templates/map.zip"] = zipBytes(t, "../escaped.txt")
	if err := applyTemplates(ctx, root, store, mounts.Name(), templates[3:4], false); err == nil {
		t.Fatal("accepted ZIP traversal")
	}
	assertMissing(t, root, "world/escaped.txt")
}

func gzipTar(t *testing.T) []byte {
	t.Helper()
	var buf bytes.Buffer
	gzipWriter := gzip.NewWriter(&buf)
	if _, err := gzipWriter.Write(tarBytes(t, tar.Header{Name: "gzip.txt"})); err != nil {
		t.Fatal(err)
	}
	if err := gzipWriter.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func zipBytes(t *testing.T, name string) []byte {
	t.Helper()
	var buf bytes.Buffer
	writer := zip.NewWriter(&buf)
	entry, err := writer.Create(name)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(entry, "zip"); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}
