// Package agent runs Paper and coordinates its pod lifecycle.
package agent

import (
	"encoding/json"
	"fmt"
	"maps"
	"net"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"k8s.io/apimachinery/pkg/util/validation"
)

const (
	minecraftPort  = 25565
	snapshotGrace  = 600
	ephemeralGrace = 30
)

// Config describes a single Paper instance and its runtime dependencies.
type Config struct {
	RequireSnapshot                              bool
	Identity                                     *pb.ServerIdentity
	DataDir, PluginDir, Namespace, PodIP, PodUID string
	VelocitySecret, ControlToken                 string
	MemoryMB, RetainSnapshots                    int
	Snapshot                                     bool
	Hosting                                      bool
	SnapshotPrefix                               string
	BackupInterval, Grace                        time.Duration
	Plugins                                      []string
	Templates                                    []api.TemplateFile
	S3Endpoint, S3Bucket, S3Region               string
}

// LoadConfig parses the operator's environment plus local runtime overrides.
func LoadConfig() (Config, error) {
	return readConfig(os.Getenv)
}

func acceptsControlToken(kind pb.ServerKind) bool {
	return kind == pb.ServerKind_SERVER_KIND_LOBBY || kind == pb.ServerKind_SERVER_KIND_PERSISTENT
}

// LocalIdentity supplies the issued lobby or world-scoped identity to Paper.
func (c Config) LocalIdentity() *pb.ServerIdentity {
	id := c.Identity
	local := &pb.ServerIdentity{
		ServerId: id.ServerId, Kind: id.Kind, GameType: id.GameType, TemplateId: id.TemplateId,
		Region: id.Region, Fleet: id.Fleet, MaxPlayers: id.MaxPlayers, Settings: maps.Clone(id.Settings),
		OwnerUuid: id.OwnerUuid, DisplayName: id.DisplayName, NatsUrl: id.NatsUrl,
	}
	if acceptsControlToken(id.Kind) {
		local.ControlplaneUrl, local.ControlplaneToken = id.ControlplaneUrl, c.ControlToken
	}
	return local
}

func readConfig(env func(string) string) (Config, error) {
	cfg := Config{RequireSnapshot: env("NEXUS_REQUIRE_SNAPSHOT") == "true", Hosting: env("NEXUS_HOSTING") == "true",
		Identity: &pb.ServerIdentity{
			ServerId: env("NEXUS_SERVER_ID"), GameType: env("NEXUS_GAME_TYPE"), TemplateId: env("NEXUS_TEMPLATE"),
			Region: env("NEXUS_REGION"), Fleet: env("NEXUS_FLEET"), OwnerUuid: env("NEXUS_OWNER_UUID"),
			DisplayName: env("NEXUS_DISPLAY_NAME"), ControlplaneUrl: env("NEXUS_CONTROLPLANE_URL"),
			NatsUrl: env("NEXUS_NATS_URL"),
		},
		DataDir: valueOr(env("NEXUS_DATA_DIR"), "/data"), PluginDir: valueOr(env("NEXUS_PLUGIN_DIR"), "/opt/nexus/plugins"),
		Namespace:      valueOr(env("NEXUS_POD_NAMESPACE"), env("POD_NAMESPACE")),
		PodUID:         env("NEXUS_POD_UID"),
		PodIP:          valueOr(env("NEXUS_POD_IP"), env("POD_IP")),
		VelocitySecret: env("NEXUS_VELOCITY_SECRET"), ControlToken: env("NEXUS_TOKEN"),
		S3Endpoint: env("NEXUS_S3_ENDPOINT"), S3Bucket: env("NEXUS_S3_BUCKET"),
		S3Region: valueOr(env("NEXUS_S3_REGION"), "us-east-1"),
	}
	if id := cfg.Identity.ServerId; id != "" && len(validation.IsDNS1123Label(id)) > 0 {
		return Config{}, fmt.Errorf("invalid NEXUS_SERVER_ID")
	}
	if cfg.PodIP != "" && net.ParseIP(cfg.PodIP) == nil {
		return Config{}, fmt.Errorf("invalid pod IP")
	}
	kind := strings.ToUpper(env("NEXUS_SERVER_KIND"))
	kind = strings.TrimPrefix(kind, "SERVER_KIND_")
	if kind == "CUSTOMGAME" {
		kind = "CUSTOM_GAME"
	}
	if kind != "" {
		value, ok := pb.ServerKind_value["SERVER_KIND_"+kind]
		if !ok {
			return Config{}, fmt.Errorf("invalid NEXUS_SERVER_KIND")
		}
		cfg.Identity.Kind = pb.ServerKind(value)
	}
	switch strings.ToLower(env("NEXUS_PERSISTENCE_MODE")) {
	case "", "ephemeral":
	case "snapshot":
		cfg.Snapshot = true
	default:
		return Config{}, fmt.Errorf("invalid NEXUS_PERSISTENCE_MODE")
	}
	cfg.SnapshotPrefix = strings.TrimSuffix(env("NEXUS_SNAPSHOT_PREFIX"), "/")
	if cfg.SnapshotPrefix == "" && cfg.Identity.ServerId != "" {
		cfg.SnapshotPrefix = "servers/" + cfg.Identity.ServerId
	}
	if p := cfg.SnapshotPrefix; p != "" && (!filepath.IsLocal(p) || p == "." || p != path.Clean(p) || strings.ContainsAny(p, "\\\r\n")) {
		return Config{}, fmt.Errorf("invalid NEXUS_SNAPSHOT_PREFIX")
	}

	backupSeconds, graceSeconds, maxPlayers := 0, ephemeralGrace, 20
	if cfg.Snapshot {
		graceSeconds = snapshotGrace
	}
	for _, setting := range []struct {
		key      string
		min, max int
		target   *int
	}{
		{"NEXUS_MEMORY_MB", 128, 1 << 24, &cfg.MemoryMB},
		{"NEXUS_MAX_PLAYERS", 1, 1 << 16, &maxPlayers},
		{"NEXUS_RETAIN_SNAPSHOTS", 1, 1 << 16, &cfg.RetainSnapshots},
		{"NEXUS_BACKUP_INTERVAL_SECONDS", 0, 1<<31 - 1, &backupSeconds},
		{"NEXUS_TERMINATION_GRACE_PERIOD_SECONDS", 5, 1<<31 - 1, &graceSeconds},
	} {
		raw := env(setting.key)
		if raw == "" {
			continue
		}
		value, err := strconv.Atoi(raw)
		if value == 0 && err == nil && (setting.key == "NEXUS_RETAIN_SNAPSHOTS" || setting.key == "NEXUS_MEMORY_MB" || setting.key == "NEXUS_MAX_PLAYERS") {
			continue
		}
		if err != nil || value < setting.min || value > setting.max {
			return Config{}, fmt.Errorf("%s must be an integer from %d to %d", setting.key, setting.min, setting.max)
		}
		*setting.target = value
	}
	if cfg.MemoryMB == 0 {
		cfg.MemoryMB = 1024
	}
	if cfg.RetainSnapshots == 0 {
		cfg.RetainSnapshots = 5
	}
	cfg.Identity.MaxPlayers = int32(maxPlayers)
	cfg.BackupInterval = time.Duration(backupSeconds) * time.Second
	cfg.Grace = time.Duration(graceSeconds) * time.Second

	if raw := env("NEXUS_SETTINGS"); raw != "" {
		if err := json.Unmarshal([]byte(raw), &cfg.Identity.Settings); err != nil {
			return Config{}, fmt.Errorf("NEXUS_SETTINGS must be a JSON object of string values")
		}
	}
	if raw := env("NEXUS_TEMPLATE_FILES"); raw != "" {
		if err := json.Unmarshal([]byte(raw), &cfg.Templates); err != nil {
			return Config{}, fmt.Errorf("NEXUS_TEMPLATE_FILES must be a JSON array of TemplateFile")
		}
	}
	for _, plugin := range strings.Split(env("NEXUS_PLUGINS"), ",") {
		plugin = strings.TrimSpace(plugin)
		if plugin == "" {
			continue
		}
		if plugin != filepath.Base(plugin) || strings.ContainsAny(plugin, "\\:\r\n") || !strings.HasSuffix(plugin, ".jar") {
			return Config{}, fmt.Errorf("invalid jar name in NEXUS_PLUGINS")
		}
		cfg.Plugins = append(cfg.Plugins, plugin)
	}

	return cfg, nil
}

func valueOr(value, fallback string) string {
	if value != "" {
		return value
	}
	return fallback
}
