package agent

import (
	"archive/zip"
	"compress/gzip"
	"context"
	"errors"
	"fmt"
	"github.com/magiconair/properties"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/smithy-go"
)

type quarantine struct {
	data *os.Root
	name string
	root *os.Root
}

func temporaryRoot(data *os.Root, purpose string) (quarantine, error) {
	dir, err := os.MkdirTemp(data.Name(), internalPrefix+purpose+"-")
	if err != nil {
		return quarantine{}, err
	}
	name := filepath.Base(dir)
	root, err := data.OpenRoot(name)
	if err != nil {
		data.RemoveAll(name)
		return quarantine{}, err
	}
	return quarantine{data: data, name: name, root: root}, nil
}

func (q quarantine) close() {
	q.root.Close()
	q.data.RemoveAll(q.name)
}

var errInvalidWorldUpload = errors.New("invalid uploaded world")

const (
	maxImportBytes   = 1 << 30
	maxImportEntries = 20_000
	maxNBTBytes      = 16 << 20
)

func (s *s3Store) getWorldUpload(ctx context.Context, bucket, key, etag string, length int64) (io.ReadCloser, error) {
	res, err := s.client.GetObject(ctx, &s3.GetObjectInput{Bucket: &bucket, Key: &key, IfMatch: &etag})
	if err != nil {
		var apiErr smithy.APIError
		if errors.As(err, &apiErr) && slices.Contains([]string{"PreconditionFailed", "NoSuchKey", "NotFound"}, apiErr.ErrorCode()) {
			return nil, errInvalidWorldUpload
		}
		return nil, err
	}
	if aws.ToString(res.ETag) != etag || aws.ToInt64(res.ContentLength) != length {
		res.Body.Close()
		return nil, errInvalidWorldUpload
	}
	return res.Body, nil
}

func extractWorldUpload(ctx context.Context, input io.Reader, stage *os.Root, compressed, expanded int64) error {
	if compressed <= 0 || compressed > maxImportBytes || expanded <= 0 {
		return errInvalidWorldUpload
	}
	file, err := os.CreateTemp(stage.Name(), internalPrefix+"world-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	size, err := io.Copy(file, io.LimitReader(contextReader{ctx, input}, compressed+1))
	if err != nil {
		return err
	}
	if size != compressed {
		return errInvalidWorldUpload
	}
	if err := checkZIPDirectory(file, size); err != nil {
		return err
	}
	reader, err := zip.NewReader(file, size)
	if err != nil || len(reader.File) == 0 || len(reader.File) > maxImportEntries {
		return errInvalidWorldUpload
	}
	// Determine the single optional enclosing directory. Arbitrary directories
	// such as plugins, datapacks, and config are never promoted from an upload.
	level := ""
	for _, entry := range reader.File {
		clean, err := archivePath(entry.Name)
		if err != nil || !utf8SafeArchivePath(entry.Name, clean) ||
			(!entry.Mode().IsRegular() && !entry.Mode().IsDir()) {
			return errInvalidWorldUpload
		}
		if entry.Mode().IsRegular() && path.Base(clean) == "level.dat" {
			if level != "" || strings.Count(clean, "/") > 1 {
				return errInvalidWorldUpload
			}
			level = clean
		}
	}
	if level == "" {
		return errInvalidWorldUpload
	}
	prefix := path.Dir(level)
	var total uint64
	for _, entry := range reader.File {
		if err := ctx.Err(); err != nil {
			return err
		}
		if entry.UncompressedSize64 > uint64(expanded)-total {
			return errInvalidWorldUpload
		}
		total += entry.UncompressedSize64
		if entry.Mode().IsDir() {
			if entry.UncompressedSize64 != 0 {
				return errInvalidWorldUpload
			}
			continue
		}
		name := entry.Name
		if prefix != "." {
			var ok bool
			name, ok = strings.CutPrefix(name, prefix+"/")
			if !ok {
				continue
			}
		}
		if !worldImportFile(name) {
			continue
		}
		if name == "level.dat" && (entry.UncompressedSize64 == 0 || entry.UncompressedSize64 > maxNBTBytes) {
			return errInvalidWorldUpload
		}
		body, err := entry.Open()
		if err != nil {
			return errInvalidWorldUpload
		}
		extractErr := writeExtracted(stage, name, entry.Mode(), contextReader{ctx, body}, int64(entry.UncompressedSize64))
		if err := errors.Join(extractErr, body.Close()); err != nil {
			var filesystemError *fs.PathError
			if ctx.Err() != nil || errors.As(err, &filesystemError) && !errors.Is(err, fs.ErrExist) {
				return err
			}
			return errInvalidWorldUpload
		}
	}
	return validateLevelDat(ctx, stage)
}

func utf8SafeArchivePath(raw, clean string) bool {
	return len(raw) <= 255 && utf8.ValidString(raw) && clean != "." && strings.TrimSuffix(raw, "/") == clean &&
		!strings.ContainsAny(raw, "\r\n\t")
}

var worldRegionPath = regexp.MustCompile(`^(?:(?:DIM-1|DIM1|dimensions/minecraft/(?:overworld|the_nether|the_end))/)?(?:region|entities|poi)/r\.-?[0-9]{1,9}\.-?[0-9]{1,9}\.mca$`)

func worldImportFile(name string) bool {
	return name == "level.dat" || worldRegionPath.MatchString(name)
}

func validateLevelDat(ctx context.Context, stage *os.Root) error {
	file, err := stage.Open("level.dat")
	if err != nil {
		return errInvalidWorldUpload
	}
	defer file.Close()
	gz, err := gzip.NewReader(file)
	if err != nil {
		return errInvalidWorldUpload
	}
	defer gz.Close()
	return readLevelNBT(contextReader{ctx, gz})
}

var safeWorldName = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,64}$`)

func offlineWorldName(data *os.Root) (string, error) {
	raw, err := data.ReadFile("server.properties")
	if errors.Is(err, fs.ErrNotExist) {
		return "world", nil
	}
	if err != nil {
		return "", err
	}
	props := properties.NewProperties()
	props.DisableExpansion = true
	if err := props.Load(raw, properties.UTF8); err != nil {
		return "", err
	}
	name := props.GetString("level-name", "world")
	reserved := []string{"plugins", "config", "logs", "cache", "versions", "libraries", "crash-reports"}
	if !safeWorldName.MatchString(name) || slices.Contains(reserved, strings.ToLower(name)) {
		return "", fmt.Errorf("unsupported level name for world import")
	}
	return name, nil
}

func replaceOfflineWorld(data *os.Root, world string, stage quarantine) error {
	for _, old := range []string{world, world + "_nether", world + "_the_end"} {
		if err := data.RemoveAll(old); err != nil {
			return err
		}
	}
	return data.Rename(stage.name, world)
}
