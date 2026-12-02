package v1alpha1

import (
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

// TemplateFile is fetched by the agent into the server directory before boot.
type TemplateFile struct {
	// s3://bucket/key(.tar.zst) | https://... | configmap://<name>/<key>
	Source string `json:"source"`
	// Destination relative to /data. Archives (.tar.zst/.tar.gz/.zip) are extracted into it.
	Path string `json:"path"`
	// Only fetch on first boot (persistent servers), never overwrite restored files.
	InitialOnly bool `json:"initialOnly,omitempty"`
}

// TemplateOption mirrors nexus.v1.TemplateOption for the lobby "create server" UI.
type TemplateOption struct {
	Key          string   `json:"key"`
	DisplayName  string   `json:"displayName"`
	Description  string   `json:"description,omitempty"`
	Type         string   `json:"type"` // bool|int|string|enum|multi_enum
	DefaultValue string   `json:"defaultValue,omitempty"`
	Choices      []string `json:"choices,omitempty"`
	Min          int32    `json:"min,omitempty"`
	Max          int32    `json:"max,omitempty"`
}

type ServerTemplateSpec struct {
	DisplayName string     `json:"displayName"`
	Description string     `json:"description,omitempty"`
	Kind        ServerKind `json:"kind"`
	GameType    string     `json:"gameType"`
	// Bukkit Material used as lobby icon.
	Icon  string `json:"icon,omitempty"`
	Image string `json:"image"`
	// Plugin jars (by file name in /opt/nexus/plugins) the agent links into /data/plugins.
	Plugins    []string                    `json:"plugins,omitempty"`
	MemoryMB   int32                       `json:"memoryMB,omitempty"`
	JVMFlags   []string                    `json:"jvmFlags,omitempty"`
	Resources  corev1.ResourceRequirements `json:"resources,omitempty"`
	Env        []corev1.EnvVar             `json:"env,omitempty"`
	Files      []TemplateFile              `json:"files,omitempty"`
	MaxPlayers int32                       `json:"maxPlayers,omitempty"`
	// Default settings merged under MinecraftServer.spec.settings.
	DefaultSettings map[string]string `json:"defaultSettings,omitempty"`
	Options         []TemplateOption  `json:"options,omitempty"`
	Persistence     PersistenceSpec   `json:"persistence,omitempty"`
	Lifecycle       LifecycleSpec     `json:"lifecycle,omitempty"`
	Placement       PlacementSpec     `json:"placement,omitempty"`
	// Players may create servers from this template via the lobby.
	PlayerCreatable bool `json:"playerCreatable,omitempty"`
	// Minimum plan id required ("free", "plus", "pro").
	RequiredPlan string `json:"requiredPlan,omitempty"`
	// Visibility of servers created from this template when the request does not choose one.
	// Custom games use Private so a host's lobby stays invite-only until they open it.
	// +kubebuilder:validation:Enum=Public;Unlisted;Private
	// +optional
	DefaultVisibility string `json:"defaultVisibility,omitempty"`
}

// +kubebuilder:object:root=true
// +kubebuilder:resource:shortName=mct,categories=nexus
// +kubebuilder:printcolumn:name="Kind",type=string,JSONPath=`.spec.kind`
// +kubebuilder:printcolumn:name="Game",type=string,JSONPath=`.spec.gameType`
// +kubebuilder:printcolumn:name="Creatable",type=boolean,JSONPath=`.spec.playerCreatable`

// ServerTemplate is a reusable blueprint for MinecraftServers.
type ServerTemplate struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`
	Spec              ServerTemplateSpec `json:"spec,omitempty"`
}

// +kubebuilder:object:root=true

type ServerTemplateList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []ServerTemplate `json:"items"`
}

func init() {
	SchemeBuilder.Register(&ServerTemplate{}, &ServerTemplateList{})
}
