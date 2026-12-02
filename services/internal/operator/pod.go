package operator

import (
	"cmp"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/util/intstr"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/utils/ptr"
)

const domain = "nexus.jcedeno.us/"
const podHash = domain + "pod-spec-hash"
const admittedHash = domain + "admitted-spec-hash"
const launchImage = domain + "launch-image"
const inputHash = domain + "server-input-hash"

// PodConfig supplies cluster-specific defaults for runtime pods.
type PodConfig struct {
	// Hosting enables owner tools on control-plane-managed player worlds.
	Hosting bool `json:",omitempty"`
	// PerServerNATS mounts each server's own broker Secret instead of a role Secret.
	PerServerNATS bool
	// DisableOfficialModeration turns off Paper moderation on network-operated workloads.
	DisableOfficialModeration                                                                       bool
	SourceURL                                                                                       string
	CredentialWait                                                                                  time.Duration
	LobbyNATSSecret, OfficialNATSSecret, SnapshotWriterSecret, TemplateReaderSecret                 string
	Secret, ControlPlaneURL, NATSURL, NATSSecret, NATSKey, S3Endpoint, S3Bucket, S3Region, DataSize string
}

func digest(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	return fmt.Sprintf("%x", sha256.Sum256(b))
}

// Kubernetes defaults and admission mutate pod specs at creation. Record that
// admitted spec once and ignore fields updated as part of scheduling or debugging.
func liveHash(p *core.Pod) string {
	spec := p.Spec
	spec.NodeName = ""
	spec.SchedulingGates = nil
	spec.EphemeralContainers = nil
	return digest(spec)
}

func serverHash(s *api.MinecraftServer, c PodConfig) string {
	spec := s.Spec
	spec.Lifecycle.DesiredState = ""
	c.Hosting = c.Hosting && usesHostingRuntime(s)
	return digest(struct {
		Spec       api.MinecraftServerSpec
		Config     PodConfig
		Moderation bool
	}{spec, c, paperModerationEnabled(s, c)})
}
func usesHostingRuntime(s *api.MinecraftServer) bool {
	return s.Spec.Kind == api.KindPersistent && s.Spec.OwnerUUID != "" &&
		s.Annotations[domain+"controlplane-managed"] == "true" && s.Annotations[domain+"official-realm"] == ""
}

func agentName(id string) string { return "nexus-agent-" + id }

func labels(s api.MinecraftServerSpec) map[string]string {
	l := map[string]string{api.LabelServerID: s.ServerID, api.LabelGameType: s.GameType, api.LabelKind: string(s.Kind)}
	if s.Fleet != "" {
		l[api.LabelFleet] = s.Fleet
	}
	if s.OwnerUUID != "" {
		l[api.LabelOwner] = s.OwnerUUID
	}
	return l
}
func podAffinity(kind api.ServerKind) *core.Affinity {
	a := &core.Affinity{NodeAffinity: &core.NodeAffinity{PreferredDuringSchedulingIgnoredDuringExecution: []core.PreferredSchedulingTerm{{
		Weight: 100, Preference: core.NodeSelectorTerm{MatchExpressions: []core.NodeSelectorRequirement{{Key: api.LabelNodePool, Operator: core.NodeSelectorOpIn, Values: []string{"dedicated"}}}},
	}}}}
	if kind == api.KindLobby {
		a.PodAntiAffinity = &core.PodAntiAffinity{PreferredDuringSchedulingIgnoredDuringExecution: []core.WeightedPodAffinityTerm{{
			Weight: 100, PodAffinityTerm: core.PodAffinityTerm{TopologyKey: core.LabelHostname, LabelSelector: &meta.LabelSelector{MatchLabels: map[string]string{api.LabelKind: string(kind)}}},
		}}}
	}
	return a
}

func probe(path string) *core.Probe {
	return &core.Probe{ProbeHandler: core.ProbeHandler{HTTPGet: &core.HTTPGetAction{Path: path, Port: intstr.FromInt32(9101)}}, PeriodSeconds: 10, TimeoutSeconds: 3, FailureThreshold: 3}
}
func envInt(v int32) string { return strconv.FormatInt(int64(v), 10) }
func runtimeEnv(s api.MinecraftServerSpec, t *api.ServerTemplate, c PodConfig, moderation bool, limitMi int64) []core.EnvVar {
	settings, _ := json.Marshal(s.Settings)
	files, _ := json.Marshal(append([]api.TemplateFile{}, t.Spec.Files...))
	kind := strings.ToUpper(string(s.Kind))
	if s.Kind == api.KindCustomGame {
		kind = "CUSTOM_GAME"
	}
	flags := append(slices.Clone(t.Spec.JVMFlags), fmt.Sprintf("-Xmx%dm", HeapMB(limitMi)))
	vals := map[string]string{
		"JAVA_TOOL_OPTIONS":             strings.Join(flags, " "),
		"NEXUS_SOURCE_URL":              c.SourceURL,
		"NEXUS_SERVER_ID":               s.ServerID,
		"NEXUS_SERVER_KIND":             kind,
		"NEXUS_GAME_TYPE":               s.GameType,
		"NEXUS_TEMPLATE":                s.TemplateRef,
		"NEXUS_REGION":                  s.Placement.Region,
		"NEXUS_FLEET":                   s.Fleet,
		"NEXUS_DISPLAY_NAME":            s.DisplayName,
		"NEXUS_OWNER_UUID":              s.OwnerUUID,
		"NEXUS_MAX_PLAYERS":             envInt(s.MaxPlayers),
		"NEXUS_MEMORY_MB":               strconv.FormatInt(limitMi, 10),
		"NEXUS_SETTINGS":                string(settings),
		"NEXUS_PLUGINS":                 strings.Join(t.Spec.Plugins, ","),
		"NEXUS_TEMPLATE_FILES":          string(files),
		"NEXUS_CONTROLPLANE_URL":        c.ControlPlaneURL,
		"NEXUS_NATS_URL":                c.NATSURL,
		"NEXUS_S3_ENDPOINT":             c.S3Endpoint,
		"NEXUS_S3_BUCKET":               c.S3Bucket,
		"NEXUS_S3_REGION":               c.S3Region,
		"NEXUS_AGENT_URL":               "http://127.0.0.1:9100",
		"NEXUS_PERSISTENCE_MODE":        string(s.Persistence.Mode),
		"NEXUS_SNAPSHOT_PREFIX":         s.Persistence.SnapshotPrefix,
		"NEXUS_BACKUP_INTERVAL_SECONDS": envInt(s.Persistence.BackupIntervalSeconds),
		"NEXUS_RETAIN_SNAPSHOTS":        envInt(s.Persistence.RetainSnapshots),
		"NEXUS_IDLE_TIMEOUT_SECONDS":    envInt(s.Lifecycle.IdleTimeoutSeconds),
		"NEXUS_MAX_LIFETIME_SECONDS":    envInt(s.Lifecycle.MaxLifetimeSeconds),
	}
	env := make([]core.EnvVar, 0, len(vals)+7)
	natsSecret, natsKey := c.NATSSecret, c.NATSKey
	if s.Kind == api.KindLobby && s.OwnerUUID == "" && c.LobbyNATSSecret != "" {
		natsSecret = c.LobbyNATSSecret
	} else if moderation && c.OfficialNATSSecret != "" {
		natsSecret = c.OfficialNATSSecret
	}
	if c.PerServerNATS {
		natsSecret, natsKey = workload.NATSSecretPrefix+s.ServerID, workload.NATSURLKey
	}
	if c.Hosting {
		vals["NEXUS_HOSTING"] = "true"
	}
	vals["NEXUS_MODERATION_ENABLED"] = strconv.FormatBool(moderation)
	if natsSecret != "" {
		delete(vals, "NEXUS_NATS_URL")
		env = append(env, core.EnvVar{Name: "NEXUS_NATS_URL", ValueFrom: &core.EnvVarSource{SecretKeyRef: &core.SecretKeySelector{LocalObjectReference: core.LocalObjectReference{Name: natsSecret}, Key: natsKey}}})
	}
	for k, v := range vals {
		env = append(env, core.EnvVar{Name: k, Value: strings.ReplaceAll(v, "$", "$$")})
	}
	addSecret := func(name, secret, key string, optional bool) {
		env = append(env, core.EnvVar{Name: name, ValueFrom: &core.EnvVarSource{SecretKeyRef: &core.SecretKeySelector{LocalObjectReference: core.LocalObjectReference{Name: secret}, Key: key, Optional: ptr.To(optional)}}})
	}
	addSecret("NEXUS_VELOCITY_SECRET", c.Secret, "NEXUS_VELOCITY_SECRET", false)
	if mountsToken(s) {
		addSecret(workload.TokenKey, workload.TokenSecretPrefix+s.ServerID, workload.TokenKey, true)
		// The agent reads renewed tokens from the projected file.
		env = append(env, core.EnvVar{Name: workload.TokenFileVariable, Value: workload.TokenMountPath + "/" + workload.TokenKey})
	}
	if s.Persistence.Mode == api.PersistenceSnapshot {
		writer := strings.ReplaceAll(cmp.Or(c.SnapshotWriterSecret, "nexus-snapshot-{serverID}"), "{serverID}", s.ServerID)
		for _, key := range []string{"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} {
			addSecret(key, writer, key, false)
		}
	}
	for _, file := range t.Spec.Files {
		if u, err := url.Parse(file.Source); err == nil && u.Scheme == "s3" {
			for _, key := range []string{"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} {
				addSecret("NEXUS_TEMPLATE_"+key, cmp.Or(c.TemplateReaderSecret, "nexus-template-reader"), key, false)
			}
			break
		}
	}
	for name, field := range map[string]string{"NEXUS_POD_UID": "metadata.uid", "NEXUS_POD_IP": "status.podIP", "NEXUS_POD_NAMESPACE": "metadata.namespace"} {
		env = append(env, core.EnvVar{Name: name, ValueFrom: &core.EnvVarSource{FieldRef: &core.ObjectFieldSelector{FieldPath: field}}})
	}
	grace := "30"
	if s.Persistence.Mode == api.PersistenceSnapshot {
		grace = "600"
	}
	env = append(env, core.EnvVar{Name: "NEXUS_TERMINATION_GRACE_PERIOD_SECONDS", Value: grace})
	slices.SortFunc(env, func(a, b core.EnvVar) int { return strings.Compare(a.Name, b.Name) })
	// Preserve the declaration order of custom variables for Kubernetes $(VAR) expansion.
	reserved := map[string]bool{"NEXUS_REQUIRE_SNAPSHOT": true, "NEXUS_HOSTING": true, "NEXUS_TOKEN": true, workload.TokenFileVariable: true, "NEXUS_MODERATION_ENABLED": true, "AWS_ACCESS_KEY_ID": true, "AWS_SECRET_ACCESS_KEY": true, "NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID": true, "NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY": true}
	for _, v := range env {
		reserved[v.Name] = true
	}
	offsets := map[string]int{}
	for _, extra := range [][]core.EnvVar{t.Spec.Env, s.Env} {
		for _, v := range extra {
			if reserved[v.Name] {
				continue
			}
			if i, ok := offsets[v.Name]; ok {
				env[i] = v
			} else {
				offsets[v.Name] = len(env)
				env = append(env, v)
			}
		}
	}
	return env
}

// mountsToken reports whether the pod receives the server's control-plane
// token for Lobby, Persistent and game pods.
func mountsToken(s api.MinecraftServerSpec) bool {
	return s.Kind == api.KindPersistent || workload.ControlTokenRole(s.Kind, s.OwnerUUID, false) != ""
}

// Workload metadata is assigned by the fleet controller or control plane.
func paperModerationEnabled(server *api.MinecraftServer, c PodConfig) bool {
	s := server.Spec
	if c.DisableOfficialModeration || s.OwnerUUID != "" {
		return false
	}
	managed := server.Annotations[domain+"controlplane-managed"] == "true"
	realm := managed && server.Annotations[workload.OfficialRealmAnnotation] != ""
	switch s.Kind {
	case api.KindLobby:
		return true
	case api.KindMinigame:
		arena := managed && strings.HasPrefix(server.Name, "cup-") && s.Settings["tournament.arena"] == server.Name
		return s.Fleet != "" || realm || arena
	case api.KindPersistent:
		return realm
	default:
		return false
	}
}

func buildPod(server *api.MinecraftServer, t *api.ServerTemplate, c PodConfig) (*core.Pod, error) {
	c.Hosting = c.Hosting && usesHostingRuntime(server)
	if err := validateTemplate(t); err != nil {
		return nil, err
	}
	s := resolve(server, t)
	if err := validatePersistence(s.Kind, s.Persistence.Mode); err != nil {
		return nil, err
	}
	if s.ServerID != server.Name || len(validation.IsDNS1123Label(s.ServerID)) != 0 {
		return nil, fmt.Errorf("serverID must equal metadata.name and be a DNS label")
	}
	if s.MemoryMB <= 0 || s.MaxPlayers <= 0 {
		return nil, fmt.Errorf("memoryMB and maxPlayers must be positive")
	}
	if _, ok := s.Resources.Limits[core.ResourceMemory]; !ok {
		s.Resources.Limits[core.ResourceMemory] = *resource.NewQuantity(int64(s.MemoryMB)<<20, resource.BinarySI)
	}
	limit := s.Resources.Limits.Memory()
	if limit.Value() < 128<<20 {
		return nil, fmt.Errorf("memory limit must be at least 128Mi")
	}
	if _, ok := s.Resources.Requests[core.ResourceMemory]; !ok {
		s.Resources.Requests[core.ResourceMemory] = limit.DeepCopy()
	}
	if s.Resources.Requests.Memory().Cmp(*limit) > 0 {
		return nil, fmt.Errorf("memory request exceeds limit")
	}
	size, err := resource.ParseQuantity(c.DataSize)
	if err != nil || size.Sign() <= 0 {
		return nil, fmt.Errorf("invalid data size %q", c.DataSize)
	}
	grace := int64(30)
	if s.Persistence.Mode == api.PersistenceSnapshot {
		grace = 600
	}
	p := s.Placement
	if p.Region != "" {
		p.NodeSelector[api.LabelRegion] = p.Region
	}
	if p.NodePool != "" {
		p.NodeSelector[api.LabelNodeGroup] = p.NodePool
	}
	priority := "nexus-minigame"
	switch s.Kind {
	case api.KindLobby, api.KindLimbo:
		priority = "nexus-lobby"
	case api.KindPersistent:
		priority = "nexus-persistent"
	}

	container := core.Container{
		Name: "server", Image: s.Image, WorkingDir: "/data",
		Resources: s.Resources,
		Env:       runtimeEnv(s, t, c, paperModerationEnabled(server, c), limit.Value()>>20),
		Ports: []core.ContainerPort{
			{Name: "minecraft", ContainerPort: 25565},
			{Name: "agent", ContainerPort: 9101},
		},
		ReadinessProbe: probe("/readyz"), LivenessProbe: probe("/healthz"),
		SecurityContext: &core.SecurityContext{
			AllowPrivilegeEscalation: ptr.To(false),
			ReadOnlyRootFilesystem:   ptr.To(true),
			Capabilities:             &core.Capabilities{Drop: []core.Capability{"ALL"}},
		},
		VolumeMounts: []core.VolumeMount{{Name: "data", MountPath: "/data"}, {Name: "tmp", MountPath: "/tmp"}},
	}
	volumes := []core.Volume{
		{Name: "data", VolumeSource: core.VolumeSource{EmptyDir: &core.EmptyDirVolumeSource{SizeLimit: &size}}},
		{Name: "tmp", VolumeSource: core.VolumeSource{EmptyDir: &core.EmptyDirVolumeSource{}}},
	}
	if projection := templateProjection(t.Spec.Files); projection != nil {
		volumes = append(volumes, core.Volume{Name: "templates", VolumeSource: core.VolumeSource{Projected: projection}})
		container.VolumeMounts = append(container.VolumeMounts, core.VolumeMount{Name: "templates", MountPath: "/etc/nexus/templates", ReadOnly: true})
	}
	if mountsToken(s) {
		// The file follows Secret updates, so a renewed or late token needs no restart.
		volumes = append(volumes, core.Volume{Name: "token", VolumeSource: core.VolumeSource{Secret: &core.SecretVolumeSource{
			SecretName: workload.TokenSecretPrefix + s.ServerID, Optional: ptr.To(true), DefaultMode: ptr.To[int32](0440),
			Items: []core.KeyToPath{{Key: workload.TokenKey, Path: workload.TokenKey}},
		}}})
		container.VolumeMounts = append(container.VolumeMounts, core.VolumeMount{Name: "token", MountPath: workload.TokenMountPath, ReadOnly: true})
	}
	pod := &core.Pod{
		ObjectMeta: meta.ObjectMeta{
			Name: s.ServerID, Namespace: server.Namespace, Labels: labels(s),
			OwnerReferences: owner(server, "MinecraftServer"),
			Annotations:     map[string]string{inputHash: serverHash(server, c), launchImage: s.Image},
		},
		Spec: core.PodSpec{
			ServiceAccountName: agentName(s.ServerID), EnableServiceLinks: ptr.To(false),
			RestartPolicy: core.RestartPolicyNever, TerminationGracePeriodSeconds: &grace,
			NodeSelector: p.NodeSelector, Affinity: podAffinity(s.Kind),
			Tolerations:       append(p.Tolerations, core.Toleration{Key: api.TaintBurst, Operator: core.TolerationOpEqual, Value: "true", Effect: core.TaintEffectNoSchedule}),
			PriorityClassName: cmp.Or(p.PriorityClassName, priority),
			SecurityContext: &core.PodSecurityContext{
				RunAsNonRoot: ptr.To(true), RunAsUser: ptr.To(int64(1000)), RunAsGroup: ptr.To(int64(1000)), FSGroup: ptr.To(int64(1000)),
				SeccompProfile: &core.SeccompProfile{Type: core.SeccompProfileTypeRuntimeDefault},
			},
			Volumes: volumes, Containers: []core.Container{container},
		},
	}
	if s.Persistence.Mode == api.PersistenceSnapshot {
		pod.Spec.RestartPolicy = core.RestartPolicyOnFailure
	}
	pod.Annotations[podHash] = digest(pod.Spec)
	return pod, nil
}

// Project just the selected keys. The agent needs no API permissions on ConfigMaps.
func templateProjection(files []api.TemplateFile) *core.ProjectedVolumeSource {
	var sources []core.VolumeProjection
	seen := map[string]bool{}
	for _, f := range files {
		u, _ := url.Parse(f.Source) // Already checked by validateTemplate.
		if u.Scheme != "configmap" {
			continue
		}
		key := strings.TrimPrefix(u.Path, "/")
		target := u.Host + "/" + key
		if seen[target] {
			continue
		}
		seen[target] = true
		sources = append(sources, core.VolumeProjection{ConfigMap: &core.ConfigMapProjection{
			LocalObjectReference: core.LocalObjectReference{Name: u.Host},
			Items:                []core.KeyToPath{{Key: key, Path: target}},
		}})
	}
	if len(sources) == 0 {
		return nil
	}
	return &core.ProjectedVolumeSource{Sources: sources}
}

func owner(obj meta.Object, kind string) []meta.OwnerReference {
	return []meta.OwnerReference{{APIVersion: api.GroupVersion.String(), Kind: kind, Name: obj.GetName(), UID: obj.GetUID(), Controller: ptr.To(true)}}
}

// HeapMB returns the JVM heap for a container memory limit, reserving a fixed native budget
// (metaspace, code cache, threads, profilers and the in-pod agent) of max(256 MiB, 25%).
// The agent applies the same formula; keep them in sync.
func HeapMB(limitMB int64) int64 {
	return max(128, limitMB-max(256, limitMB/4))
}
