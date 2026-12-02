package controlplane

import (
	"bytes"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"slices"
	"strings"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"sigs.k8s.io/yaml"
)

// HostingConfig is the operator-reviewed policy for hosted worlds.
type HostingConfig struct {
	Plans map[string]struct {
		PluginSlots   int32 `json:"pluginSlots"`
		RestorePoints int32 `json:"restorePoints"`
		UploadMiB     int64 `json:"uploadMiB"`
		Console       bool  `json:"console"`
	} `json:"plans"`
	Supporters map[string]struct {
		PluginSlots   int32 `json:"pluginSlots"`
		RestorePoints int32 `json:"restorePoints"`
		UploadMiB     int64 `json:"uploadMiB"`
		Console       bool  `json:"console"`
	} `json:"supporters"`
	Console struct {
		Allow             []string `json:"allow"`
		Deny              []string `json:"deny"`
		CommandsPerMinute int      `json:"commandsPerMinute"`
	} `json:"console"`
	Plugins []struct {
		ID            string   `json:"id"`
		Name          string   `json:"name"`
		MinimumPlan   string   `json:"minimumPlan"`
		Compatibility string   `json:"compatibility"`
		Templates     []string `json:"templates"`
		Releases      []struct {
			Version string `json:"version"`
			URL     string `json:"url"`
			SHA256  string `json:"sha256"`
		} `json:"releases"`
	} `json:"plugins"`
}

// LoadHostingConfig validates the catalog and hosting limits before they are used.
func LoadHostingConfig(filename string) (HostingConfig, error) {
	var cfg HostingConfig
	raw, err := os.ReadFile(filename)
	if err != nil {
		return cfg, err
	}
	if err := yaml.UnmarshalStrict(raw, &cfg); err != nil {
		return cfg, err
	}
	validLimits := func(plugins, points int32, upload int64) bool {
		return plugins >= 0 && plugins <= 32 && points >= 0 && points <= 50 && upload >= 0 && upload <= 1024
	}
	for plan, limits := range cfg.Plans {
		if !validLabel(plan) || !validLimits(limits.PluginSlots, limits.RestorePoints, limits.UploadMiB) {
			return cfg, fmt.Errorf("invalid hosting limits for plan %q", plan)
		}
	}
	for id, bonus := range cfg.Supporters {
		if !validLabel(id) || !validLimits(bonus.PluginSlots, bonus.RestorePoints, bonus.UploadMiB) {
			return cfg, fmt.Errorf("invalid hosting bonus for supporter %q", id)
		}
	}
	if cfg.Console.CommandsPerMinute < 1 || cfg.Console.CommandsPerMinute > 30 {
		return cfg, errors.New("hosting console requires 1–30 commands per minute")
	}
	for _, command := range cfg.Console.Allow {
		if !slices.Contains([]string{"list", "say", "time", "weather", "difficulty"}, command) {
			return cfg, fmt.Errorf("unsafe hosting console command %q", command)
		}
	}
	ids := map[string]bool{}
	for _, plugin := range cfg.Plugins {
		if !validLabel(plugin.ID) || len(plugin.ID) > 48 || ids[plugin.ID] || plugin.Name == "" ||
			plugin.Compatibility == "" || len(plugin.Templates) == 0 || len(plugin.Releases) == 0 {
			return cfg, fmt.Errorf("invalid hosting plugin %q", plugin.ID)
		}
		ids[plugin.ID] = true
		if _, ok := cfg.Plans[plugin.MinimumPlan]; !ok {
			return cfg, fmt.Errorf("invalid minimum plan for plugin %q", plugin.ID)
		}
		versions := map[string]bool{}
		for _, release := range plugin.Releases {
			u, err := url.Parse(release.URL)
			hash, hashErr := hex.DecodeString(release.SHA256)
			if release.Version == "" || len(release.Version) > 80 || versions[release.Version] ||
				err != nil || !validHostingArtifactURL(u) || hashErr != nil || len(hash) != 32 || bytes.Equal(hash, make([]byte, 32)) {
				return cfg, fmt.Errorf("invalid release of hosting plugin %q", plugin.ID)
			}
			versions[release.Version] = true
		}
	}
	return cfg, nil
}

func validHostingArtifactURL(u *url.URL) bool {
	return u.Scheme == "https" && u.User == nil && u.RawQuery == "" && u.Fragment == "" &&
		(u.Host == "cdn.modrinth.com" && strings.HasPrefix(u.Path, "/data/") ||
			u.Host == "hangarcdn.papermc.io" && strings.HasPrefix(u.Path, "/plugins/")) &&
		strings.HasSuffix(strings.ToLower(u.Path), ".jar")
}

func (c HostingConfig) limits(plan, supporter string) *v1.HostingLimits {
	base, bonus := c.Plans[plan], c.Supporters[supporter]
	return &v1.HostingLimits{
		PluginSlots:   min(32, base.PluginSlots+bonus.PluginSlots),
		RestorePoints: min(50, base.RestorePoints+bonus.RestorePoints),
		UploadBytes:   min(1024, base.UploadMiB+bonus.UploadMiB) << 20,
		Console:       base.Console || bonus.Console,
	}
}
