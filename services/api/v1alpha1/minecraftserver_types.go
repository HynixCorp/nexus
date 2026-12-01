package v1alpha1

import (
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

// +kubebuilder:validation:Enum=Lobby;Minigame;Persistent;CustomGame;Limbo
type ServerKind string

const (
	KindLobby      ServerKind = "Lobby"
	KindMinigame   ServerKind = "Minigame"
	KindPersistent ServerKind = "Persistent"
	KindCustomGame ServerKind = "CustomGame"
	KindLimbo      ServerKind = "Limbo"
)

// +kubebuilder:validation:Enum=Running;Hibernated;Terminated
type DesiredState string

const (
	DesiredRunning    DesiredState = "Running"
	DesiredHibernated DesiredState = "Hibernated"
	DesiredTerminated DesiredState = "Terminated"
)

// ServerPhase mirrors nexus.v1.ServerPhase.
// +kubebuilder:validation:Enum=Pending;Restoring;Starting;Ready;Draining;Stopping;Hibernating;Hibernated;Failed;Terminated
type ServerPhase string

const (
	PhasePending     ServerPhase = "Pending"
	PhaseRestoring   ServerPhase = "Restoring"
	PhaseStarting    ServerPhase = "Starting"
	PhaseReady       ServerPhase = "Ready"
	PhaseDraining    ServerPhase = "Draining"
	PhaseStopping    ServerPhase = "Stopping"
	PhaseHibernating ServerPhase = "Hibernating"
	PhaseHibernated  ServerPhase = "Hibernated"
	PhaseFailed      ServerPhase = "Failed"
	PhaseTerminated  ServerPhase = "Terminated"
)

// +kubebuilder:validation:Enum=Ephemeral;Snapshot
type PersistenceMode string

const (
	// Ephemeral: world discarded when the pod ends (minigames, lobbies, custom games).
	PersistenceEphemeral PersistenceMode = "Ephemeral"
	// Snapshot: world restored from S3 on start and uploaded on hibernate + periodically.
	PersistenceSnapshot PersistenceMode = "Snapshot"
)

type PersistenceSpec struct {
	// +kubebuilder:default=Ephemeral
	Mode PersistenceMode `json:"mode,omitempty"`
	// S3 key prefix, default "servers/<serverID>/".
	SnapshotPrefix string `json:"snapshotPrefix,omitempty"`
	// Periodic backup while running (0 = only on hibernate).
	BackupIntervalSeconds    int32 `json:"backupIntervalSeconds,omitempty"`
	BackupIntervalSecondsSet bool  `json:"-"`
	// +kubebuilder:default=5
	RetainSnapshots int32 `json:"retainSnapshots,omitempty"`
}

type LifecycleSpec struct {
	// +kubebuilder:default=Running
	DesiredState DesiredState `json:"desiredState,omitempty"`
	// Hibernate (Snapshot) or terminate (Ephemeral) after this many seconds with zero players. 0 = never.
	IdleTimeoutSeconds    int32 `json:"idleTimeoutSeconds,omitempty"`
	IdleTimeoutSecondsSet bool  `json:"-"`
	// Hard cap on a single run (custom games). 0 = unlimited.
	MaxLifetimeSeconds    int32 `json:"maxLifetimeSeconds,omitempty"`
	MaxLifetimeSecondsSet bool  `json:"-"`
	// Allow a server-list ping (resolved by hostname) to wake this server.
	WakeOnPing bool `json:"wakeOnPing,omitempty"`
}

type PlacementSpec struct {
	Region string `json:"region,omitempty"`
	// Force a specific NodePool (e.g. a premium cloud region). Empty = dedicated first, burst overflow.
	NodePool     string              `json:"nodePool,omitempty"`
	NodeSelector map[string]string   `json:"nodeSelector,omitempty"`
	Tolerations  []corev1.Toleration `json:"tolerations,omitempty"`
	// Priority class for preemption (lobbies > minigames > persistent free tier).
	PriorityClassName string `json:"priorityClassName,omitempty"`
}

// MinecraftServerSpec is the desired state of one server instance.
type MinecraftServerSpec struct {
	// Stable id assigned by the control plane (equals metadata.name).
	ServerID string `json:"serverID"`
	// ServerTemplate this server was created from; template values are defaults for empty fields.
	TemplateRef string     `json:"templateRef"`
	Kind        ServerKind `json:"kind"`
	GameType    string     `json:"gameType"`
	// Runtime image override (default from template).
	Image       string                      `json:"image,omitempty"`
	DisplayName string                      `json:"displayName,omitempty"`
	OwnerUUID   string                      `json:"ownerUUID,omitempty"`
	MaxPlayers  int32                       `json:"maxPlayers,omitempty"`
	MemoryMB    int32                       `json:"memoryMB,omitempty"`
	Resources   corev1.ResourceRequirements `json:"resources,omitempty"`
	Env         []corev1.EnvVar             `json:"env,omitempty"`
	// Game settings exposed to plugins via NEXUS_SETTINGS (JSON object).
	Settings    map[string]string `json:"settings,omitempty"`
	Persistence PersistenceSpec   `json:"persistence,omitempty"`
	Lifecycle   LifecycleSpec     `json:"lifecycle,omitempty"`
	Placement   PlacementSpec     `json:"placement,omitempty"`
	// Name of the owning ServerFleet, if any.
	Fleet string `json:"fleet,omitempty"`
}

type SnapshotRef struct {
	RetirementID string      `json:"retirement_id,omitempty"`
	PodUID       string      `json:"pod_uid,omitempty"`
	Kind         string      `json:"kind,omitempty"`
	Key          string      `json:"key,omitempty"`
	SizeBytes    int64       `json:"sizeBytes,omitempty"`
	SHA256       string      `json:"sha256,omitempty"`
	Time         metav1.Time `json:"time,omitempty"`
}

// MinecraftServerStatus is the observed state.
type MinecraftServerStatus struct {
	Phase    ServerPhase `json:"phase,omitempty"`
	PodName  string      `json:"podName,omitempty"`
	PodIP    string      `json:"podIP,omitempty"`
	Port     int32       `json:"port,omitempty"`
	NodeName string      `json:"nodeName,omitempty"`
	// Live values copied from agent heartbeats (best effort; authoritative copy lives in NATS KV).
	Players          int32        `json:"players,omitempty"`
	GameState        string       `json:"gameState,omitempty"`
	LastActivityTime *metav1.Time `json:"lastActivityTime,omitempty"`
	ReadyTime        *metav1.Time `json:"readyTime,omitempty"`
	StartedTime      *metav1.Time `json:"startedTime,omitempty"`
	LastSnapshot     *SnapshotRef `json:"lastSnapshot,omitempty"`
	Message          string       `json:"message,omitempty"`
	// +listType=map
	// +listMapKey=type
	Conditions         []metav1.Condition `json:"conditions,omitempty"`
	ObservedGeneration int64              `json:"observedGeneration,omitempty"`
}

// +kubebuilder:object:root=true
// +kubebuilder:subresource:status
// +kubebuilder:resource:shortName=mcs;mcserver,categories=nexus
// +kubebuilder:printcolumn:name="Kind",type=string,JSONPath=`.spec.kind`
// +kubebuilder:printcolumn:name="Game",type=string,JSONPath=`.spec.gameType`
// +kubebuilder:printcolumn:name="Phase",type=string,JSONPath=`.status.phase`
// +kubebuilder:printcolumn:name="Players",type=integer,JSONPath=`.status.players`
// +kubebuilder:printcolumn:name="Node",type=string,JSONPath=`.status.nodeName`
// +kubebuilder:printcolumn:name="Age",type=date,JSONPath=`.metadata.creationTimestamp`

// MinecraftServer is one Paper server instance (lobby, minigame, persistent world, custom game).
type MinecraftServer struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`

	Spec   MinecraftServerSpec   `json:"spec,omitempty"`
	Status MinecraftServerStatus `json:"status,omitempty"`
}

// +kubebuilder:object:root=true

type MinecraftServerList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []MinecraftServer `json:"items"`
}

func init() {
	SchemeBuilder.Register(&MinecraftServer{}, &MinecraftServerList{})
}
