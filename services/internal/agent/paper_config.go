package agent

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"unicode/utf8"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/magiconair/properties"
	"go.yaml.in/yaml/v3"
)

const (
	paperGlobal = "config/paper-global.yml"
	configLimit = 4 << 20
)

type paperProfile struct {
	view, simulation                        int
	mobRange, monsters, animals, chunkSaves int
}

func profileFor(kind pb.ServerKind) paperProfile {
	switch kind {
	case pb.ServerKind_SERVER_KIND_LOBBY, pb.ServerKind_SERVER_KIND_LIMBO:
		return paperProfile{5, 3, 3, 0, 0, 8}
	case pb.ServerKind_SERVER_KIND_MINIGAME, pb.ServerKind_SERVER_KIND_CUSTOM_GAME:
		return paperProfile{8, 4, 4, 30, 8, 12}
	default:
		return paperProfile{9, 5, 5, 50, 10, 16}
	}
}

func renderPaper(data *os.Root, cfg Config) error {
	managed := cfg.Identity.ServerId != "" || cfg.VelocitySecret != ""
	if managed && (strings.TrimSpace(cfg.VelocitySecret) != cfg.VelocitySecret || cfg.VelocitySecret == "" || strings.ContainsAny(cfg.VelocitySecret, "\r\n")) {
		return fmt.Errorf("NEXUS_VELOCITY_SECRET must be nonempty, one line, and have no surrounding whitespace")
	}
	persistent := cfg.Snapshot || cfg.Identity.Kind == pb.ServerKind_SERVER_KIND_PERSISTENT
	profile := profileFor(cfg.Identity.Kind)
	if err := renderProperties(data, cfg, profile, managed, persistent); err != nil {
		return err
	}
	for _, config := range []struct {
		file     string
		settings []yamlSetting
	}{
		{paperGlobal, []yamlSetting{
			{"proxies.velocity.enabled", managed, true},
			{"proxies.velocity.online-mode", true, true},
			{"proxies.velocity.secret", cfg.VelocitySecret, true},
			{"proxies.bungee-cord.online-mode", true, false},
			{"chunk-loading-basic.player-max-chunk-generate-rate", 18.0, false},
		}},
		{"bukkit.yml", []yamlSetting{
			{"spawn-limits.monsters", profile.monsters, !persistent},
			{"spawn-limits.animals", profile.animals, !persistent},
			{"ticks-per.autosave", 6000, false},
		}},
		{"spigot.yml", []yamlSetting{
			{"settings.bungeecord", false, true},
			{"world-settings.default.mob-spawn-range", profile.mobRange, !persistent},
		}},
		{"config/paper-world-defaults.yml", []yamlSetting{
			{"chunks.max-auto-save-chunks-per-tick", profile.chunkSaves, !persistent},
		}},
	} {
		if cfg.Hosting && config.file == "config/paper-world-defaults.yml" {
			config.settings = append(config.settings,
				yamlSetting{"command-blocks.force-follow-perm-level", true, true},
				yamlSetting{"command-blocks.permissions-level", 0, true})
		}
		if cfg.Hosting && config.file == "bukkit.yml" {
			config.settings = append(config.settings, yamlSetting{"settings.update-folder", "update", true})
		}
		before, err := readConfigFile(data, config.file)
		if err != nil {
			return err
		}
		after, err := mergeYAML(before, config.settings)
		if err != nil {
			return fmt.Errorf("render %s: %w", config.file, err)
		}
		if err := writeDataFile(data, config.file, bytes.NewReader(after), configLimit); err != nil {
			return err
		}
	}
	return writeDataFile(data, "eula.txt", strings.NewReader("eula=true\n"), configLimit)
}

func renderProperties(data *os.Root, cfg Config, profile paperProfile, managed, persistent bool) error {
	const filename = "server.properties"
	raw, err := readConfigFile(data, filename)
	if err != nil {
		return err
	}
	encoding := properties.UTF8
	if !utf8.Valid(raw) {
		encoding = properties.ISO_8859_1
	}
	props := properties.NewProperties()
	props.DisableExpansion = true
	props.WriteSeparator = "="
	if err := props.Load(raw, encoding); err != nil {
		return fmt.Errorf("read %s: %w", filename, err)
	}
	for _, entry := range []struct {
		key, value string
		force      bool
	}{
		{"server-port", strconv.Itoa(minecraftPort), true},
		{"server-ip", "", true},
		{"online-mode", strconv.FormatBool(!managed), true},
		{"enforce-secure-profile", strconv.FormatBool(!managed), true},
		{"max-players", strconv.Itoa(int(cfg.Identity.MaxPlayers)), true},
		{"motd", valueOr(cfg.Identity.Settings["motd"], valueOr(cfg.Identity.DisplayName, "Nexus")), !persistent},
		{"view-distance", strconv.Itoa(profile.view), !persistent},
		{"simulation-distance", strconv.Itoa(profile.simulation), !persistent},
		{"spawn-protection", "0", false},
		{"enable-rcon", "false", cfg.Hosting},
		// Paper generates white-list=true with an empty whitelist, which refuses every proxied player.
		// Ephemeral managed servers never whitelist; persistent worlds default to off but keep the owner's
		// choice (the survival plugin toggles it at runtime and Paper persists it here).
		{"white-list", "false", managed && !persistent},
		{"enforce-whitelist", "false", managed && !persistent},
	} {
		if _, exists := props.Get(entry.key); !exists || entry.force {
			if _, _, err := props.Set(entry.key, entry.value); err != nil {
				return err
			}
		}
	}
	if cfg.Hosting {
		for _, key := range []string{"management-server-enabled", "log-ips"} {
			if _, _, err := props.Set(key, "false"); err != nil {
				return err
			}
		}
	}
	var output bytes.Buffer
	if _, err := props.WriteComment(&output, "# ", properties.UTF8); err != nil {
		return err
	}
	return writeDataFile(data, filename, &output, configLimit)
}

type yamlSetting struct {
	path  string
	value any
	force bool
}

func mergeYAML(raw []byte, settings []yamlSetting) ([]byte, error) {
	root := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	doc := &yaml.Node{Kind: yaml.DocumentNode, Content: []*yaml.Node{root}}
	decoder := yaml.NewDecoder(bytes.NewReader(raw))
	if err := decoder.Decode(doc); err != nil && !errors.Is(err, io.EOF) {
		return nil, err
	}
	var trailing yaml.Node
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return nil, fmt.Errorf("expected a single YAML document")
	}
	root = doc.Content[0]
	if root.Tag == "!!null" {
		*root = yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	}
	for _, setting := range settings {
		if err := applyYAML(root, setting); err != nil {
			return nil, err
		}
	}
	var output bytes.Buffer
	encoder := yaml.NewEncoder(&output)
	encoder.SetIndent(2)
	if err := encoder.Encode(doc); err != nil {
		return nil, err
	}
	return output.Bytes(), encoder.Close()
}

func applyYAML(root *yaml.Node, setting yamlSetting) error {
	node := root
	parents := strings.Split(setting.path, ".")
	last := len(parents) - 1
	for level, part := range parents {
		if node.Kind == yaml.AliasNode {
			var mapping map[string]any
			if err := node.Decode(&mapping); err != nil {
				return fmt.Errorf("resolve YAML alias for %s: %w", setting.path, err)
			}
			if err := node.Encode(mapping); err != nil {
				return err
			}
		}
		if node.Kind != yaml.MappingNode {
			return fmt.Errorf("expected YAML mapping at %s", strings.Join(parents[:level], "."))
		}
		var target *yaml.Node
		for idx := 0; idx < len(node.Content); idx += 2 {
			if node.Content[idx].Value == part {
				if target != nil {
					return fmt.Errorf("duplicate YAML key %s", strings.Join(parents[:level+1], "."))
				}
				target = node.Content[idx+1]
			}
		}
		if target == nil {
			target = &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
			node.Content = append(node.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: part}, target)
		} else if level == last && !setting.force {
			return nil
		}
		node = target
	}
	old := *node
	if err := node.Encode(setting.value); err != nil {
		return err
	}
	node.HeadComment, node.LineComment, node.FootComment = old.HeadComment, old.LineComment, old.FootComment
	node.Anchor = old.Anchor
	return nil
}

func readConfigFile(data *os.Root, name string) ([]byte, error) {
	info, err := data.Lstat(name)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > configLimit {
		return nil, fmt.Errorf("invalid config file %s", name)
	}
	body, err := data.Open(name)
	if err != nil {
		return nil, err
	}
	defer body.Close()
	return io.ReadAll(io.LimitReader(body, configLimit+1))
}

func installPlugins(data *os.Root, cfg Config) error {
	if err := makeDataDirs(data, "plugins"); err != nil {
		return err
	}
	wanted, err := packagedPlugins(cfg)
	if err != nil {
		return err
	}
	plugins, err := fs.ReadDir(data.FS(), "plugins")
	if err != nil {
		return err
	}
	for _, entry := range plugins {
		name := entry.Name()
		if _, keep := wanted[name]; !keep && (firstPartyJar(name) || ownerManagedJar(name)) && !entry.IsDir() {
			if err := data.Remove(path.Join("plugins", name)); err != nil {
				return err
			}
		}
	}
	return linkPackagedPlugins(data, cfg.Plugins, wanted)
}

func packagedPlugins(cfg Config) (map[string]string, error) {
	wanted := make(map[string]string, len(cfg.Plugins))
	for _, plugin := range cfg.Plugins {
		if ownerManagedJar(plugin) {
			return nil, fmt.Errorf("packaged plugin %s uses the owner-managed jar namespace", plugin)
		}
		source, err := filepath.Abs(filepath.Join(cfg.PluginDir, plugin))
		if err != nil {
			return nil, err
		}
		info, err := os.Stat(source)
		if err != nil {
			return nil, fmt.Errorf("read packaged plugin %s: %w", plugin, err)
		}
		if !info.Mode().IsRegular() {
			return nil, fmt.Errorf("packaged plugin %s must be a regular file", plugin)
		}
		wanted[plugin] = source
	}
	return wanted, nil
}

func linkPackagedPlugins(data *os.Root, names []string, wanted map[string]string) error {
	for _, name := range names {
		dest := path.Join("plugins", name)
		if current, err := data.Readlink(dest); err == nil && current == wanted[name] {
			continue
		}
		if err := data.Remove(dest); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		if err := data.Symlink(wanted[name], dest); err != nil {
			return err
		}
	}
	return nil
}

func firstPartyJar(name string) bool {
	base, isJar := strings.CutSuffix(name, ".jar")
	if !isJar {
		return false
	}
	for _, plugin := range []string{"nexus-core", "nexus-lobby", "nexus-uhc", "nexus-meetup", "nexus-hungergames", "nexus-skywars", "nexus-fightclub", "nexus-survival", "nexus-bedwars", "nexus-duels", "nexus-bridge", "nexus-buildbattle", "nexus-murdermystery", "nexus-tntgames", "nexus-arcade", "nexus-cosmetics", "nexus-skyblock", "nexus-prison", "nexus-lifesteal", "nexus-kitpvp", "nexus-guard", "nexus-walls", "nexus-ctw", "nexus-races", "nexus-pillars", "nexus-woolbattle", "nexus-defusal", "nexus-proxy"} {
		if base == plugin {
			return true
		}
		if version, ok := strings.CutPrefix(base, plugin+"-"); ok && len(version) > 0 && version[0] >= '0' && version[0] <= '9' {
			return true
		}
	}
	return false
}
