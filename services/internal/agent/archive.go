package agent

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"

	"github.com/klauspost/compress/zstd"
)

const (
	maxArchiveBytes   int64 = 64 << 30
	maxExpandedBytes  int64 = 128 << 30
	maxArchiveEntries       = 1_000_000
	internalPrefix          = ".nexus-agent-"
)

func archivePath(name string) (string, error) {
	if strings.ContainsAny(name, "\\\x00") || strings.HasPrefix(name, "/") {
		return "", fmt.Errorf("unsafe archive path %q", name)
	}
	for _, component := range strings.Split(name, "/") {
		if component == ".." || strings.HasPrefix(component, internalPrefix) || strings.Contains(component, ":") {
			return "", fmt.Errorf("unsafe archive path %q", name)
		}
	}
	return path.Clean(name), nil
}

type archiveBudget struct {
	bytes   int64
	entries int
}

func (b *archiveBudget) add(size int64) error {
	if size < 0 || size > maxExpandedBytes-b.bytes || b.entries == maxArchiveEntries {
		return fmt.Errorf("archive exceeds extraction limits")
	}
	b.bytes += size
	b.entries++
	return nil
}

func writeExtracted(root *os.Root, name string, mode fs.FileMode, body io.Reader, size int64) error {
	safe, err := archivePath(name)
	if err != nil {
		return err
	}
	switch {
	case mode.IsDir() && size == 0:
		return root.MkdirAll(safe, 0750)
	case mode.IsRegular() && safe != ".":
		if err := root.MkdirAll(path.Dir(safe), 0750); err != nil {
			return err
		}
		out, err := root.OpenFile(safe, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		written, copyErr := io.Copy(out, io.LimitReader(body, size+1))
		closeErr := out.Close()
		if copyErr == nil && written != size {
			copyErr = fmt.Errorf("invalid file size for %q: got %d, expected %d", safe, written, size)
		}
		return errors.Join(copyErr, closeErr)
	default:
		return fmt.Errorf("unsupported archive entry %q (%v)", name, mode)
	}
}

func extractTar(input io.Reader, root *os.Root, skip func(string) bool) error {
	reader := &io.LimitedReader{R: input, N: maxExpandedBytes + (2 << 30)}
	tr := tar.NewReader(reader)
	var budget archiveBudget
	for {
		header, err := tr.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return err
		}
		if header.Typeflag != tar.TypeDir && header.Typeflag != tar.TypeReg {
			return fmt.Errorf("unsupported tar entry %q (type %d)", header.Name, header.Typeflag)
		}
		if err := budget.add(header.Size); err != nil {
			return err
		}
		if skip != nil {
			name, err := archivePath(header.Name)
			if err != nil {
				return err
			}
			if skip(name) {
				continue
			}
		}
		if err := writeExtracted(root, header.Name, header.FileInfo().Mode(), tr, header.Size); err != nil {
			return err
		}
	}
	// Consume the compression trailer and allow only zero padding past the tar EOF.
	buffer := make([]byte, 32<<10)
	for {
		n, err := reader.Read(buffer)
		for _, value := range buffer[:n] {
			if value != 0 {
				return fmt.Errorf("unexpected data beyond tar end")
			}
		}
		if err != nil {
			if errors.Is(err, io.EOF) && reader.N > 0 {
				return nil
			}
			if reader.N == 0 {
				return fmt.Errorf("tar stream exceeds extraction limit")
			}
			return err
		}
	}
}

func extractZstd(input io.Reader, root *os.Root) error {
	reader, err := zstd.NewReader(input, zstd.WithDecoderConcurrency(1), zstd.WithDecoderMaxMemory(64<<20))
	if err != nil {
		return err
	}
	defer reader.Close()
	return extractTar(reader, root, excludedPluginPath)
}

func extractGzip(input io.Reader, root *os.Root) error {
	reader, err := gzip.NewReader(input)
	if err != nil {
		return err
	}
	defer reader.Close()
	return extractTar(reader, root, nil)
}

func excludedPluginPath(name string) bool {
	top, rest, subpath := strings.Cut(name, "/")
	if !subpath || !strings.EqualFold(top, "plugins") {
		return false
	}
	dir, _, _ := strings.Cut(rest, "/")
	return strings.EqualFold(dir, "update") || strings.EqualFold(dir, ".paper-remapped") ||
		strings.EqualFold(path.Ext(name), ".jar")
}

func extractZip(ctx context.Context, input io.Reader, root *os.Root) error {
	// The ZIP central directory requires random access. Spool compressed bytes to disk.
	file, err := os.CreateTemp(root.Name(), internalPrefix+"zip-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	size, err := io.Copy(file, io.LimitReader(input, maxArchiveBytes+1))
	if err != nil || size > maxArchiveBytes {
		return errors.Join(err, fmt.Errorf("invalid ZIP download size %d", size))
	}
	reader, err := zip.NewReader(file, size)
	if err != nil {
		return err
	}
	var budget archiveBudget
	for _, entry := range reader.File {
		if err := ctx.Err(); err != nil {
			return err
		}
		if entry.UncompressedSize64 > uint64(maxExpandedBytes) {
			return fmt.Errorf("ZIP entry exceeds extraction limit")
		}
		size := int64(entry.UncompressedSize64)
		if err := budget.add(size); err != nil {
			return err
		}
		body, err := entry.Open()
		if err != nil {
			return err
		}
		extractErr := writeExtracted(root, entry.Name, entry.Mode(), contextReader{ctx, body}, size)
		if err := errors.Join(extractErr, body.Close()); err != nil {
			return err
		}
	}
	return nil
}

type contextReader struct {
	ctx context.Context
	io.Reader
}

func (r contextReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.Reader.Read(p)
}

func stageArchive(ctx context.Context, data *os.Root, destination string, extract func(*os.Root) error) error {
	dir, err := os.MkdirTemp(data.Name(), internalPrefix+"stage-")
	if err != nil {
		return err
	}
	stage := filepath.Base(dir)
	defer data.RemoveAll(stage)
	root, err := data.OpenRoot(stage)
	if err != nil {
		return err
	}
	defer root.Close()
	if err := extract(root); err != nil {
		return err
	}
	// Publish only validated entries, using renames on the same filesystem.
	return fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		target := path.Join(destination, name)
		if entry.IsDir() {
			return makeDataDirs(data, target)
		}
		return data.Rename(path.Join(stage, name), target)
	})
}

func makeDataDirs(root *os.Root, name string) error {
	if name == "." {
		return nil
	}
	dir := "."
	for part := range strings.SplitSeq(name, "/") {
		dir = path.Join(dir, part)
		if err := root.Mkdir(dir, 0750); err != nil && !errors.Is(err, fs.ErrExist) {
			return err
		}
		info, err := root.Lstat(dir)
		if err != nil {
			return err
		}
		if !info.IsDir() {
			return fmt.Errorf("%q is not a directory", dir)
		}
	}
	return nil
}

func writeDataFile(root *os.Root, name string, source io.Reader, limit int64) error {
	if err := makeDataDirs(root, path.Dir(name)); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(root.Name(), internalPrefix+"write-")
	if err != nil {
		return err
	}
	staged := filepath.Base(tmp.Name())
	defer root.Remove(staged)
	n, copyErr := io.Copy(tmp, io.LimitReader(source, limit+1))
	if err := errors.Join(copyErr, tmp.Close()); err != nil {
		return err
	}
	if n > limit {
		return fmt.Errorf("%s exceeds size limit", name)
	}
	return root.Rename(staged, name)
}
