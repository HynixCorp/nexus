package agent

import (
	"archive/tar"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"sort"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/klauspost/compress/zstd"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

const snapshotSuffix = ".tar.zst"

type receipt struct {
	PodUID       string `json:"pod_uid,omitempty"`
	RetirementID string `json:"retirement_id,omitempty"`
	Kind         string `json:"kind,omitempty"`
}
type snapshotManifest struct {
	receipt
	HostingOperation string    `json:"hosting_operation,omitempty"`
	Uninitialized    bool      `json:"uninitialized,omitempty"`
	Key              string    `json:"key"`
	Size             int64     `json:"size"`
	SHA256           string    `json:"sha256"`
	CreatedAt        time.Time `json:"created_at"`
}

func (m snapshotManifest) ref() api.SnapshotRef {
	return api.SnapshotRef{Kind: m.Kind, PodUID: m.PodUID, RetirementID: m.RetirementID, Key: m.Key, SizeBytes: m.Size, SHA256: m.SHA256, Time: metav1.NewTime(m.CreatedAt)}
}

type snapshots struct {
	store          objectStore
	bucket, prefix string
	retain         int
	recordHistory  bool
}

func (s snapshots) latest(ctx context.Context) (snapshotManifest, error) {
	body, err := s.store.get(ctx, s.bucket, s.prefix+"/latest.json")
	if err != nil {
		return snapshotManifest{}, err
	}
	defer body.Close()
	const limit = 16 << 10
	data, err := io.ReadAll(io.LimitReader(body, limit+1))
	if err != nil {
		return snapshotManifest{}, err
	}
	var manifest snapshotManifest
	if len(data) > limit || json.Unmarshal(data, &manifest) != nil ||
		!validSHA(manifest.SHA256) || manifest.Size <= 0 || manifest.Size > maxArchiveBytes || manifest.CreatedAt.IsZero() {
		return snapshotManifest{}, fmt.Errorf("invalid snapshot manifest")
	}
	if _, err := s.snapshotTime(manifest.Key); err != nil {
		return snapshotManifest{}, err
	}
	return manifest, nil
}

func validSHA(value string) bool {
	raw, err := hex.DecodeString(value)
	return err == nil && len(raw) == sha256.Size
}

func (s snapshots) snapshotTime(key string) (time.Time, error) {
	name, ok := strings.CutPrefix(key, s.prefix+"/snapshots/")
	if !ok || !strings.HasSuffix(name, snapshotSuffix) {
		return time.Time{}, fmt.Errorf("snapshot key %q is outside this server's snapshot path", key)
	}
	stamp, err := time.Parse(time.RFC3339Nano, strings.TrimSuffix(name, snapshotSuffix))
	if err != nil {
		return time.Time{}, fmt.Errorf("invalid snapshot key %q: %w", key, err)
	}
	return stamp, nil
}

func (s snapshots) restore(ctx context.Context, data *os.Root, manifest snapshotManifest) error {
	if _, err := s.snapshotTime(manifest.Key); err != nil {
		return err
	}
	body, err := s.store.get(ctx, s.bucket, manifest.Key)
	if err != nil {
		return err
	}
	defer body.Close()
	return stageArchive(ctx, data, ".", func(stage *os.Root) error {
		hash := sha256.New()
		input := &io.LimitedReader{R: contextReader{ctx, body}, N: maxArchiveBytes + 1}
		limit := input.N
		if err := extractZstd(io.TeeReader(input, hash), stage); err != nil {
			return fmt.Errorf("extract snapshot %s: %w", manifest.Key, err)
		}
		written := limit - input.N
		if input.N == 0 || (manifest.Size > 0 && written != manifest.Size) {
			return fmt.Errorf("invalid size for snapshot %s (got %d bytes)", manifest.Key, written)
		}
		got := hex.EncodeToString(hash.Sum(nil))
		if manifest.SHA256 != "" && !strings.EqualFold(manifest.SHA256, got) {
			return fmt.Errorf("SHA-256 mismatch for snapshot %s", manifest.Key)
		}
		return nil
	})
}

func (s snapshots) save(ctx context.Context, data *os.Root, now time.Time) (snapshotManifest, error) {
	return s.saveWithReceipt(ctx, data, now, receipt{Kind: "periodic"})
}

func (s snapshots) saveWithReceipt(ctx context.Context, data *os.Root, now time.Time, proof receipt) (snapshotManifest, error) {
	return s.saveWithActivation(ctx, data, now, proof, "")
}

func (s snapshots) newManifest(now time.Time, proof receipt, jobID string) snapshotManifest {
	manifest := snapshotManifest{Uninitialized: proof.Kind == "restore-unchanged", receipt: proof, CreatedAt: now.UTC(), HostingOperation: jobID}
	manifest.Key = s.prefix + "/snapshots/" + manifest.CreatedAt.Format(time.RFC3339Nano) + snapshotSuffix
	return manifest
}

func (s snapshots) saveWithActivation(ctx context.Context, data *os.Root, now time.Time, proof receipt, jobID string) (snapshotManifest, error) {
	manifest := s.newManifest(now, proof, jobID)
	hash := sha256.New()
	input, output := io.Pipe()
	streamed := make(chan error, 1)
	counter := boundedWriter{Writer: io.MultiWriter(output, hash)}
	go func() {
		err := archiveData(ctx, data, &counter)
		output.CloseWithError(err)
		streamed <- err
	}()
	uploadErr := s.store.upload(ctx, s.bucket, manifest.Key, input)
	input.CloseWithError(uploadErr)
	if err := errors.Join(uploadErr, <-streamed); err != nil {
		return snapshotManifest{}, fmt.Errorf("upload snapshot: %w", err)
	}
	manifest.Size = counter.size
	manifest.SHA256 = hex.EncodeToString(hash.Sum(nil))
	return s.commitArchive(ctx, manifest)
}

func (s snapshots) commitArchive(ctx context.Context, manifest snapshotManifest) (snapshotManifest, error) {
	if s.recordHistory {
		body, err := json.Marshal(manifest)
		if err != nil {
			return snapshotManifest{}, err
		}
		if err := s.store.put(ctx, s.bucket, manifest.Key+".json", body); err != nil {
			return snapshotManifest{}, fmt.Errorf("publish snapshot integrity metadata: %w", err)
		}
	}
	return s.publish(ctx, manifest)
}

func (s snapshots) publish(ctx context.Context, manifest snapshotManifest) (snapshotManifest, error) {
	body, err := json.Marshal(manifest)
	if err != nil {
		return snapshotManifest{}, err
	}
	if err := s.store.put(ctx, s.bucket, s.prefix+"/latest.json", body); err != nil {
		return snapshotManifest{}, fmt.Errorf("publish snapshot manifest: %w", err)
	}
	return manifest, nil
}

type boundedWriter struct {
	io.Writer
	size int64
}

func (b *boundedWriter) Write(p []byte) (int, error) {
	if int64(len(p)) > maxArchiveBytes-b.size {
		return 0, fmt.Errorf("snapshot exceeds compressed size limit")
	}
	n, err := b.Writer.Write(p)
	b.size += int64(n)
	return n, err
}

func archiveData(ctx context.Context, data *os.Root, output io.Writer) error {
	compressed, err := zstd.NewWriter(output, zstd.WithEncoderConcurrency(1), zstd.WithEncoderLevel(zstd.SpeedFastest))
	if err != nil {
		return err
	}
	archive := tar.NewWriter(compressed)
	var budget archiveBudget
	walkErr := fs.WalkDir(data.FS(), ".", func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if name == "." {
			return nil
		}
		if excludedFromSnapshot(name) || (!entry.IsDir() && !entry.Type().IsRegular()) {
			if entry.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		return archiveEntry(ctx, archive, data, name, entry, &budget)
	})
	return errors.Join(walkErr, archive.Close(), compressed.Close())
}

// archiveEntry writes one directory or regular file. A regular file is opened first and its header
// comes from the open descriptor, so a plugin that atomically replaces the file mid-walk cannot make
// the archive copy the old size's worth of bytes from the new file. A file that vanishes between
// listing and opening (a plugin's staging file) is skipped.
func archiveEntry(ctx context.Context, archive *tar.Writer, data *os.Root, name string, entry fs.DirEntry,
	budget *archiveBudget) error {
	if _, err := archivePath(name); err != nil {
		return err
	}
	if entry.IsDir() {
		info, err := entry.Info()
		if err != nil {
			return err
		}
		header, err := archiveHeader(info, name)
		if err != nil {
			return err
		}
		return archive.WriteHeader(header)
	}
	if name == paperGlobal {
		info, err := entry.Info()
		if err != nil {
			return err
		}
		header, err := archiveHeader(info, name)
		if err != nil {
			return err
		}
		// Every server shares the proxy credential. Restore regenerates this key from the pod Secret.
		raw, err := readConfigFile(data, name)
		if err != nil {
			return err
		}
		raw, err = mergeYAML(raw, []yamlSetting{{"proxies.velocity.secret", "", true}})
		if err != nil {
			return err
		}
		header.Size = int64(len(raw))
		if err := budget.add(header.Size); err != nil {
			return err
		}
		if err := archive.WriteHeader(header); err != nil {
			return err
		}
		_, err = io.Copy(archive, bytes.NewReader(raw))
		return err
	}
	body, err := data.Open(name)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	info, err := body.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return errors.Join(err, body.Close())
	}
	header, err := archiveHeader(info, name)
	if err == nil {
		err = budget.add(header.Size)
	}
	if err == nil {
		err = archive.WriteHeader(header)
	}
	if err == nil {
		_, err = io.CopyN(archive, contextReader{ctx, body}, header.Size)
	}
	return errors.Join(err, body.Close())
}

// archiveHeader builds a reproducible tar header for name: no owner identity, root-relative path.
func archiveHeader(info fs.FileInfo, name string) (*tar.Header, error) {
	header, err := tar.FileInfoHeader(info, "")
	if err != nil {
		return nil, err
	}
	header.Name, header.Uid, header.Gid = name, 0, 0
	header.Uname, header.Gname = "", ""
	return header, nil
}

func excludedFromSnapshot(name string) bool {
	base := path.Base(name)
	if base == "session.lock" || strings.HasPrefix(base, internalPrefix) || name == "plugins/.paper-remapped" {
		return true
	}
	top, _, _ := strings.Cut(name, "/")
	switch top {
	case "logs", "cache", "crash-reports", "libraries", "versions":
		return true
	}
	return path.Dir(name) == "plugins" && strings.EqualFold(path.Ext(name), ".jar")
}

func (s snapshots) prune(ctx context.Context, keep string) error {
	keys, err := s.store.list(ctx, s.bucket, s.prefix+"/snapshots/")
	if err != nil {
		return err
	}
	markers, err := s.store.list(ctx, s.bucket, s.prefix+"/points/")
	if err != nil {
		// A storage outage must not allow pruning pinned archives.
		return err
	}
	pinned, err := s.pinnedSnapshots(ctx, markers)
	if err != nil {
		return err
	}
	known := make(map[string]bool, len(keys))
	for _, key := range keys {
		known[key] = true
	}
	type datedKey struct {
		key string
		at  time.Time
	}
	var snapshots []datedKey
	for _, key := range keys {
		if key == keep || pinned[key] {
			continue
		}
		if at, err := s.snapshotTime(key); err == nil {
			snapshots = append(snapshots, datedKey{key, at})
		} else if archive, sidecar := strings.CutSuffix(key, ".json"); sidecar && !known[archive] {
			// A crash can leave a sidecar for an archive deleted by an earlier prune.
			if _, err := s.snapshotTime(archive); err == nil {
				if err := s.store.delete(ctx, s.bucket, key); err != nil {
					return err
				}
			}
		}
	}
	sort.Slice(snapshots, func(i, j int) bool {
		return snapshots[i].at.After(snapshots[j].at)
	})
	var deletionErr error
	for _, entry := range snapshots[min(max(s.retain-1, 0), len(snapshots)):] {
		err := s.store.delete(ctx, s.bucket, entry.key)
		if err == nil && known[entry.key+".json"] {
			err = s.store.delete(ctx, s.bucket, entry.key+".json")
		}
		deletionErr = errors.Join(deletionErr, err)
	}
	return deletionErr
}
