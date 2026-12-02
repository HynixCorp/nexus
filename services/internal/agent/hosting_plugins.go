package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	managedJarPrefix = "nexus-owner-"
	hostedJarLimit   = 32 << 20
)

var managedPluginID = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,46}[a-z0-9])?$`)

func ownerManagedJar(name string) bool {
	id, jar := strings.CutSuffix(name, ".jar")
	return jar && strings.HasPrefix(id, managedJarPrefix)
}

func approvedPluginSource(raw string) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Scheme == "https" && u.User == nil && u.RawQuery == "" && u.Fragment == "" &&
		(u.Host == "cdn.modrinth.com" && strings.HasPrefix(u.Path, "/data/") ||
			u.Host == "hangarcdn.papermc.io" && strings.HasPrefix(u.Path, "/plugins/")) &&
		strings.HasSuffix(strings.ToLower(u.Path), ".jar")
}

func installHostedPlugins(ctx context.Context, data *os.Root, cfg Config, plugins []*pb.HostingPluginInstall, logger *slog.Logger) (map[string]string, map[string]string, error) {
	if len(plugins) > 32 {
		return nil, nil, errors.New("too many approved plugins")
	}
	if err := makeDataDirs(data, "plugins"); err != nil {
		return nil, nil, err
	}
	packaged, err := packagedPlugins(cfg)
	if err != nil {
		return nil, nil, err
	}
	stage, err := temporaryRoot(data, "plugins")
	if err != nil {
		return nil, nil, err
	}
	defer stage.close()
	client := &http.Client{
		Timeout:       30 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	active, failures := make(map[string]string), make(map[string]string)
	verified, downloaded := make(map[string]bool), make(map[string]string)
	for _, plugin := range plugins {
		id, release := plugin.GetId(), plugin.GetRelease()
		if !managedPluginID.MatchString(id) || !approvedPluginSource(release.GetSourceUrl()) ||
			!validSHA(release.GetSha256()) || release.GetVersion() == "" {
			return nil, nil, errors.New("invalid approved plugin reference")
		}
		name := path.Join("plugins", managedJarPrefix+id+".jar")
		if hostedJarMatches(data, name, release.Sha256) {
			verified[name] = true
		} else if err := fetchHostedPlugin(ctx, client, stage.root, id, release); err != nil {
			failures[id] = "verification failed"
			continue
		} else {
			downloaded[id] = name
		}
		active[id] = release.Version
	}
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	if err := quarantineHostedPlugins(data, packaged, verified, logger); err != nil {
		return nil, nil, err
	}
	if err := linkPackagedPlugins(data, cfg.Plugins, packaged); err != nil {
		return nil, nil, err
	}
	for id, name := range downloaded {
		if err := data.Rename(path.Join(stage.name, id), name); err != nil {
			return nil, nil, err
		}
	}
	return active, failures, nil
}

func hostedJarMatches(data *os.Root, name, expected string) bool {
	info, err := data.Lstat(name)
	if err != nil || !info.Mode().IsRegular() || info.Size() > hostedJarLimit {
		return false
	}
	jar, err := data.Open(name)
	if err != nil {
		return false
	}
	defer jar.Close()
	digest := sha256.New()
	n, err := io.Copy(digest, io.LimitReader(jar, hostedJarLimit+1))
	return err == nil && n <= hostedJarLimit && strings.EqualFold(hex.EncodeToString(digest.Sum(nil)), expected)
}

func quarantineHostedPlugins(data *os.Root, packaged map[string]string, verified map[string]bool, logger *slog.Logger) error {
	var quarantineDir string
	return fs.WalkDir(data.FS(), "plugins", func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if verified[name] {
			return nil
		}
		if source, ok := packaged[strings.TrimPrefix(name, "plugins/")]; ok {
			if current, err := data.Readlink(name); err == nil && current == source {
				return nil
			}
		}
		if !excludedPluginPath(name) && entry.Type()&fs.ModeSymlink == 0 {
			return nil
		}
		if quarantineDir == "" {
			dir, err := os.MkdirTemp(data.Name(), internalPrefix+"plugin-quarantine-")
			if err != nil {
				return err
			}
			quarantineDir = filepath.Base(dir)
		}
		dest := path.Join(quarantineDir, name)
		if err := makeDataDirs(data, path.Dir(dest)); err != nil {
			return err
		}
		if err := data.Rename(name, dest); err != nil {
			return err
		}
		logger.Warn("quarantined hosted plugin path", "path", name, "quarantine", dest)
		if entry.IsDir() {
			return fs.SkipDir
		}
		return nil
	})
}

func fetchHostedPlugin(ctx context.Context, client *http.Client, stage *os.Root, filename string, release *pb.HostedPluginRelease) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, release.SourceUrl, nil)
	if err != nil {
		return err
	}
	res, err := client.Do(req)
	if err != nil {
		return errors.New("download failed")
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK || res.ContentLength > hostedJarLimit {
		return fmt.Errorf("invalid artifact response")
	}
	digest := sha256.New()
	if err := writeDataFile(stage, filename, io.TeeReader(res.Body, digest), hostedJarLimit); err != nil {
		return err
	}
	if !strings.EqualFold(hex.EncodeToString(digest.Sum(nil)), release.Sha256) {
		return errors.Join(errors.New("artifact SHA-256 mismatch"), stage.Remove(filename))
	}
	return nil
}
