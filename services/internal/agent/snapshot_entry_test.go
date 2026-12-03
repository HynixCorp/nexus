package agent

import (
	"archive/tar"
	"bytes"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"testing"
)

// staleEntry returns the directory entry for name as a walk would have seen it before a change.
func staleEntry(t *testing.T, root *os.Root, name string) fs.DirEntry {
	t.Helper()
	entries, err := fs.ReadDir(root.FS(), filepath.Dir(name))
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if entry.Name() == filepath.Base(name) {
			return entry
		}
	}
	t.Fatalf("no entry for %s", name)
	return nil
}

func TestArchiveEntryUsesTheOpenedFileAfterAtomicReplace(t *testing.T) {
	dir := t.TempDir()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(dir, "plugins/NexusPrison"), 0o755))
	target := filepath.Join(dir, "plugins/NexusPrison/players.json")
	must(os.WriteFile(target, []byte(`{"v":1}`), 0o644))
	root, err := os.OpenRoot(dir)
	must(err)
	defer root.Close()
	entry := staleEntry(t, root, "plugins/NexusPrison/players.json")

	// A plugin saves atomically between the walk listing the file and the archiver opening it.
	newer := []byte(`{"v":2,"players":{"a":1,"b":2,"c":3}}`)
	staging := target + ".tmp"
	must(os.WriteFile(staging, newer, 0o644))
	must(os.Rename(staging, target))

	var out bytes.Buffer
	archive := tar.NewWriter(&out)
	var budget archiveBudget
	must(archiveEntry(t.Context(), archive, root, "plugins/NexusPrison/players.json", entry, &budget))
	must(archive.Close())

	reader := tar.NewReader(&out)
	header, err := reader.Next()
	must(err)
	body, err := io.ReadAll(reader)
	must(err)
	if header.Size != int64(len(newer)) || !bytes.Equal(body, newer) {
		t.Fatalf("archived %d bytes %q, want the complete newer document %q", header.Size, body, newer)
	}
}

func TestArchiveEntrySkipsAFileThatVanished(t *testing.T) {
	dir := t.TempDir()
	staging := filepath.Join(dir, "save.json.tmp")
	if err := os.WriteFile(staging, []byte("partial"), 0o644); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	entry := staleEntry(t, root, "save.json.tmp")
	if err := os.Remove(staging); err != nil {
		t.Fatal(err)
	}

	var out bytes.Buffer
	archive := tar.NewWriter(&out)
	var budget archiveBudget
	if err := archiveEntry(t.Context(), archive, root, "save.json.tmp", entry, &budget); err != nil {
		t.Fatalf("a vanished staging file must not fail the snapshot: %v", err)
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := tar.NewReader(&out).Next(); err != io.EOF {
		t.Fatalf("vanished file was archived: %v", err)
	}
}

func TestArchiveDirectoriesRespectRestoreEntryLimit(t *testing.T) {
	root := testRoot(t)
	if err := root.Mkdir("world", 0750); err != nil {
		t.Fatal(err)
	}
	entry := staleEntry(t, root, "world")
	budget := archiveBudget{entries: maxArchiveEntries - 1}
	archive := tar.NewWriter(io.Discard)
	if err := archiveEntry(t.Context(), archive, root, "world", entry, &budget); err != nil {
		t.Fatal(err)
	}
	if err := archiveEntry(t.Context(), archive, root, "world", entry, &budget); err == nil {
		t.Fatal("snapshot writer accepted more entries than restore can extract")
	}
}
