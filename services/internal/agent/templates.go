package agent

import (
	"context"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

const templateMount = "/etc/nexus/templates"

func applyTemplates(ctx context.Context, data *os.Root, store objectStore, mounts string, files []api.TemplateFile, restored bool) error {
	client := &http.Client{Timeout: 5 * time.Minute, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if req.URL.Scheme != "https" || req.URL.User != nil || len(via) >= 10 {
			return fmt.Errorf("invalid template redirect")
		}
		return nil
	}}
	for _, template := range files {
		if restored && template.InitialOnly {
			continue
		}
		if err := applyTemplate(ctx, data, store, client, mounts, template); err != nil {
			return fmt.Errorf("prepare template destination %q: %w", template.Path, err)
		}
	}
	return nil
}

func applyTemplate(ctx context.Context, data *os.Root, store objectStore, client *http.Client, mounts string, template api.TemplateFile) error {
	target, err := archivePath(template.Path)
	if err != nil || template.Path == "" {
		return fmt.Errorf("invalid template destination")
	}
	source, err := url.Parse(template.Source)
	if err != nil || source.User != nil || source.Fragment != "" {
		return fmt.Errorf("invalid template source")
	}
	input, err := openTemplate(ctx, store, client, mounts, source)
	if err != nil {
		return err
	}
	defer input.Close()
	body := contextReader{ctx, input}
	name := strings.ToLower(source.Path)
	var extract func(io.Reader, *os.Root) error
	switch {
	case strings.HasSuffix(name, ".tar.zst"):
		extract = extractZstd
	case strings.HasSuffix(name, ".tar.gz"), strings.HasSuffix(name, ".tgz"):
		extract = extractGzip
	case strings.HasSuffix(name, ".zip"):
		extract = func(r io.Reader, root *os.Root) error { return extractZip(ctx, r, root) }
	default:
		if target == "." {
			return fmt.Errorf("plain template source requires a destination filename")
		}
		return writeDataFile(data, target, body, maxArchiveBytes)
	}
	return stageArchive(ctx, data, target, func(stage *os.Root) error {
		compressed := &io.LimitedReader{R: body, N: maxArchiveBytes + 1}
		if err := extract(compressed, stage); err != nil {
			return err
		}
		if compressed.N == 0 {
			return fmt.Errorf("template exceeds compressed size limit")
		}
		return nil
	})
}

func openTemplate(ctx context.Context, store objectStore, client *http.Client, mounts string, source *url.URL) (io.ReadCloser, error) {
	switch source.Scheme {
	case "s3":
		key := strings.TrimPrefix(source.Path, "/")
		if source.Host == "" || key == "" || source.RawQuery != "" || store == nil {
			return nil, fmt.Errorf("invalid S3 template source")
		}
		return store.get(ctx, source.Host, key)
	case "https":
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, source.String(), nil)
		if err != nil {
			return nil, fmt.Errorf("invalid HTTPS template request")
		}
		response, err := client.Do(req)
		if err != nil {
			if urlErr, ok := err.(*url.Error); ok {
				return nil, fmt.Errorf("HTTPS template download: %w", urlErr.Err)
			}
			return nil, err
		}
		if response.StatusCode != http.StatusOK || response.ContentLength > maxArchiveBytes {
			response.Body.Close()
			return nil, fmt.Errorf("template download returned HTTP %d, content length %d", response.StatusCode, response.ContentLength)
		}
		return response.Body, nil
	case "configmap":
		key := strings.TrimPrefix(source.Path, "/")
		if source.Host == "" || source.Host == "." || source.Host == ".." || key == "" || key == "." || key == ".." ||
			key != path.Base(key) || strings.ContainsAny(key+source.Host, "\\:") || source.RawQuery != "" {
			return nil, fmt.Errorf("invalid ConfigMap template source")
		}
		root, err := os.OpenRoot(mounts)
		if err != nil {
			return nil, err
		}
		defer root.Close()
		return openRegular(root.FS(), path.Join(source.Host, key))
	case "":
		if !filepath.IsAbs(source.Path) || source.Host != "" || source.RawQuery != "" {
			return nil, fmt.Errorf("mounted template source must be an absolute path")
		}
		root, err := os.OpenRoot(filepath.Dir(source.Path))
		if err != nil {
			return nil, err
		}
		defer root.Close()
		return openRegular(root.FS(), filepath.Base(source.Path))
	default:
		return nil, fmt.Errorf("unsupported template scheme %q", source.Scheme)
	}
}

func openRegular(files fs.FS, name string) (io.ReadCloser, error) {
	info, err := fs.Stat(files, name)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("mounted template file must be a regular file")
	}
	return files.Open(name)
}
