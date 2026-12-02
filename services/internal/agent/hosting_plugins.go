package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path"
	"regexp"
	"strings"
	"time"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const managedJarPrefix = "nexus-owner-"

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

func installHostedPlugins(ctx context.Context, data *os.Root, plugins []*pb.HostingPluginInstall) (map[string]string, map[string]string, error) {
	client := &http.Client{
		Timeout:       30 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	if len(plugins) > 32 {
		return nil, nil, errors.New("too many approved plugins")
	}
	stage, err := temporaryRoot(data, "plugins")
	if err != nil {
		return nil, nil, err
	}
	defer stage.close()
	active, failures := make(map[string]string), make(map[string]string)
	for _, plugin := range plugins {
		id, release := plugin.GetId(), plugin.GetRelease()
		if !managedPluginID.MatchString(id) || !approvedPluginSource(release.GetSourceUrl()) ||
			!validSHA(release.GetSha256()) || release.GetVersion() == "" {
			return nil, nil, errors.New("invalid approved plugin reference")
		}
		if err := fetchHostedPlugin(ctx, client, stage.root, id, release); err != nil {
			failures[id] = "verification failed"
			continue
		}
		active[id] = release.Version
	}
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	entries, err := fs.ReadDir(data.FS(), "plugins")
	if err != nil {
		return nil, nil, err
	}
	for _, entry := range entries {
		if ownerManagedJar(entry.Name()) {
			if err := data.Remove(path.Join("plugins", entry.Name())); err != nil {
				return nil, nil, err
			}
		}
	}
	for id := range active {
		if err := data.Rename(path.Join(stage.name, id), path.Join("plugins", managedJarPrefix+id+".jar")); err != nil {
			return nil, nil, err
		}
	}
	return active, failures, nil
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
	const limit = 32 << 20
	if res.StatusCode != http.StatusOK || res.ContentLength > limit {
		return fmt.Errorf("invalid artifact response")
	}
	digest := sha256.New()
	if err := writeDataFile(stage, filename, io.TeeReader(res.Body, digest), limit); err != nil {
		return err
	}
	if !strings.EqualFold(hex.EncodeToString(digest.Sum(nil)), release.Sha256) {
		return errors.Join(errors.New("artifact SHA-256 mismatch"), stage.Remove(filename))
	}
	return nil
}
