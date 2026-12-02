package agent

import (
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func TestRenderPaperGolden(t *testing.T) {
	for _, tc := range []struct {
		name  string
		kind  pb.ServerKind
		input map[string]string
	}{
		{"lobby", pb.ServerKind_SERVER_KIND_LOBBY, nil},
		{"persistent", pb.ServerKind_SERVER_KIND_PERSISTENT, map[string]string{
			"server.properties":               "# World settings\nlevel-name=the-woods\nmotd=Your ${custom} world\nview-distance=16\nmax-players=120\nonline-mode=true\nlog-ips=true\n",
			paperGlobal:                       "# Local config\nproxies:\n  velocity:\n    enabled: false\n    secret: stale-secret\nchunk-loading-basic:\n  player-max-chunk-generate-rate: 33\nmessages:\n  kick:\n    authentication-servers-down: Friendly error\n",
			"bukkit.yml":                      "spawn-limits:\n  animals: 22\nticks-per:\n  autosave: 4500\nsettings:\n  update-folder: CustomUpdate\n",
			"spigot.yml":                      "settings:\n  bungeecord: true\nworld-settings:\n  default:\n    mob-spawn-range: 7\n  the-woods:\n    verbose: false\n",
			"config/paper-world-defaults.yml": "chunks:\n  max-auto-save-chunks-per-tick: 33\n",
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := testRoot(t)
			for name, input := range tc.input {
				testWrite(t, dir, name, input)
			}
			cfg := Config{Identity: &pb.ServerIdentity{
				ServerId: "test", Kind: tc.kind, MaxPlayers: 32, DisplayName: "Nexus 💤\nLobby",
			}, VelocitySecret: "012345", Hosting: tc.name == "persistent"}
			for range 2 {
				if err := renderPaper(dir, cfg); err != nil {
					t.Fatal(err)
				}
				for _, name := range []string{"server.properties", paperGlobal, "bukkit.yml", "spigot.yml", "config/paper-world-defaults.yml"} {
					golden, err := os.ReadFile(filepath.Join("testdata", tc.name, path.Base(name)))
					if err != nil {
						t.Fatal(err)
					}
					assertFile(t, dir, name, string(golden))
				}
				assertFile(t, dir, "eula.txt", "eula=true\n")
			}
		})
	}
}

func TestRenderPaperWhitelistDefaults(t *testing.T) {
	for _, tc := range []struct {
		name     string
		kind     pb.ServerKind
		existing string
		want     string
	}{
		{"lobby forced off", pb.ServerKind_SERVER_KIND_LOBBY, "white-list=true\nenforce-whitelist=true\n", "false"},
		{"minigame forced off", pb.ServerKind_SERVER_KIND_MINIGAME, "white-list=true\n", "false"},
		{"persistent first boot off", pb.ServerKind_SERVER_KIND_PERSISTENT, "", "false"},
		{"persistent keeps owner choice", pb.ServerKind_SERVER_KIND_PERSISTENT, "white-list=true\n", "true"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := testRoot(t)
			if tc.existing != "" {
				testWrite(t, dir, "server.properties", tc.existing)
			}
			cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test", Kind: tc.kind, MaxPlayers: 8}, VelocitySecret: "012345"}
			if err := renderPaper(dir, cfg); err != nil {
				t.Fatal(err)
			}
			raw, err := os.ReadFile(filepath.Join(dir.Name(), "server.properties"))
			if err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(string(raw), "white-list="+tc.want+"\n") {
				t.Fatalf("white-list want %s in:\n%s", tc.want, raw)
			}
		})
	}
}

func TestRenderPaperRejectsInvalidForwardingSecret(t *testing.T) {
	for _, secret := range []string{"", " padded", "padded ", "two\nlines", "two\rlines"} {
		cfg := Config{Identity: &pb.ServerIdentity{ServerId: "test"}, VelocitySecret: secret}
		if err := renderPaper(testRoot(t), cfg); err == nil {
			t.Fatal("accepted an invalid forwarding secret")
		}
	}
}

func TestInstallPluginsReplacesPackagedAndRetainsThirdParty(t *testing.T) {
	data, packaged := testRoot(t), testRoot(t)
	testWrite(t, packaged, "nexus-core.jar", "new core")
	testWrite(t, data, "plugins/nexus-core.jar", "old core")
	testWrite(t, data, "plugins/nexus-uhc-0.1.0.jar", "old game")
	testWrite(t, data, "plugins/nexus-custom.jar", "third-party")
	cfg := Config{PluginDir: packaged.Name(), Plugins: []string{"nexus-core.jar"}}
	for range 2 {
		if err := installPlugins(data, cfg); err != nil {
			t.Fatal(err)
		}
	}
	assertMissing(t, data, "plugins/nexus-uhc-0.1.0.jar")
	assertFile(t, data, "plugins/nexus-custom.jar", "third-party")
	got, err := os.ReadFile(filepath.Join(data.Name(), "plugins/nexus-core.jar"))
	if err != nil || string(got) != "new core" {
		t.Fatalf("packaged plugin was not linked: %q, %v", got, err)
	}
}

func TestLoadConfig(t *testing.T) {
	for _, tc := range []struct {
		name string
		env  map[string]string
		want string
	}{
		{name: "defaults match ephemeral operator pods"},
		{name: "snapshot defaults", env: map[string]string{"NEXUS_SERVER_ID": "world", "NEXUS_PERSISTENCE_MODE": "Snapshot", "NEXUS_MAX_PLAYERS": "0"}},
		{name: "invalid ID", env: map[string]string{"NEXUS_SERVER_ID": "x/y"}, want: "NEXUS_SERVER_ID"},
		{name: "invalid mode", env: map[string]string{"NEXUS_PERSISTENCE_MODE": "unknown"}, want: "NEXUS_PERSISTENCE_MODE"},
		{name: "invalid prefix", env: map[string]string{"NEXUS_SNAPSHOT_PREFIX": "../elsewhere"}, want: "NEXUS_SNAPSHOT_PREFIX"},
		{name: "invalid memory", env: map[string]string{"NEXUS_MEMORY_MB": "small"}, want: "NEXUS_MEMORY_MB"},
		{name: "invalid plugin", env: map[string]string{"NEXUS_PLUGINS": "../outside.jar"}, want: "NEXUS_PLUGINS"},
		{name: "invalid settings", env: map[string]string{"NEXUS_SETTINGS": "{\"size\":2}"}, want: "NEXUS_SETTINGS"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cfg, err := readConfig(func(key string) string { return tc.env[key] })
			if tc.want != "" {
				if err == nil || !strings.Contains(err.Error(), tc.want) {
					t.Fatalf("error = %v, want %s", err, tc.want)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if cfg.MemoryMB != 1024 || cfg.Identity.MaxPlayers != 20 || cfg.RetainSnapshots != 5 {
				t.Fatalf("unexpected defaults: %+v", cfg)
			}
			if cfg.Snapshot && (cfg.Grace.Seconds() != 600 || cfg.SnapshotPrefix != "servers/world") {
				t.Fatalf("unexpected snapshot defaults: %+v", cfg)
			}
			if !cfg.Snapshot && cfg.Grace.Seconds() != 30 {
				t.Fatalf("unexpected ephemeral grace: %v", cfg.Grace)
			}
		})
	}
}

func TestJVMArguments(t *testing.T) {
	t.Setenv("JAVA_TOOL_OPTIONS", "")
	t.Setenv("JDK_JAVA_OPTIONS", "")
	cfg := Config{MemoryMB: 1024, Identity: &pb.ServerIdentity{Settings: map[string]string{}}}
	cmd := []string{"java", "-jar", "/opt/nexus/paper.jar", "--nogui"}
	args := javaArguments(cfg, cmd)
	if !slices.Contains(args, "-Xmx768m") || !slices.Contains(args, "-XX:+UseG1GC") || !slices.Equal(args[len(args)-3:], cmd[1:]) {
		t.Fatalf("unexpected default args %v", args)
	}
	cfg.Identity.Settings["gc"] = "ZGC"
	args = javaArguments(cfg, cmd)
	if !slices.Contains(args, "-XX:+UseZGC") || slices.Contains(args, "-XX:+UseG1GC") {
		t.Fatalf("unexpected ZGC args %v", args)
	}
	t.Setenv("JAVA_TOOL_OPTIONS", "-XX:+UseSerialGC")
	args = javaArguments(cfg, cmd)
	if slices.Contains(args, "-XX:+UseZGC") || slices.Contains(args, "-XX:+UseG1GC") {
		t.Fatalf("default collector overrides template %v", args)
	}
}
