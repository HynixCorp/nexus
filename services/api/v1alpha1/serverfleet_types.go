package v1alpha1

import (
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

// ServerFleetSpec keeps a warm pool of ephemeral servers (lobbies, public minigames).
type ServerFleetSpec struct {
	TemplateRef string `json:"templateRef"`
	// +kubebuilder:validation:Minimum=0
	MinReplicas int32 `json:"minReplicas,omitempty"`
	// +kubebuilder:validation:Minimum=0
	MaxReplicas int32 `json:"maxReplicas"`
	// Joinable servers (Ready + GameState WAITING/STARTING, or lobby below SoftCapacity) to keep warm.
	// +kubebuilder:default=1
	Buffer int32 `json:"buffer,omitempty"`
	// Lobbies: a server counts as "joinable" while players < SoftCapacity.
	SoftCapacity int32             `json:"softCapacity,omitempty"`
	Settings     map[string]string `json:"settings,omitempty"`
	Placement    PlacementSpec     `json:"placement,omitempty"`
	// Wait this long before removing surplus idle servers.
	// +kubebuilder:default=120
	ScaleDownDelaySeconds int32 `json:"scaleDownDelaySeconds,omitempty"`
}

type ServerFleetStatus struct {
	Replicas           int32              `json:"replicas,omitempty"`
	ReadyReplicas      int32              `json:"readyReplicas,omitempty"`
	JoinableReplicas   int32              `json:"joinableReplicas,omitempty"`
	InGameReplicas     int32              `json:"inGameReplicas,omitempty"`
	Players            int32              `json:"players,omitempty"`
	Conditions         []metav1.Condition `json:"conditions,omitempty"`
	ObservedGeneration int64              `json:"observedGeneration,omitempty"`
}

// +kubebuilder:object:root=true
// +kubebuilder:subresource:status
// +kubebuilder:resource:shortName=mcf,categories=nexus
// +kubebuilder:printcolumn:name="Template",type=string,JSONPath=`.spec.templateRef`
// +kubebuilder:printcolumn:name="Replicas",type=integer,JSONPath=`.status.replicas`
// +kubebuilder:printcolumn:name="Joinable",type=integer,JSONPath=`.status.joinableReplicas`
// +kubebuilder:printcolumn:name="InGame",type=integer,JSONPath=`.status.inGameReplicas`
// +kubebuilder:printcolumn:name="Players",type=integer,JSONPath=`.status.players`

// ServerFleet maintains a buffered pool of MinecraftServers from one template.
type ServerFleet struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`
	Spec              ServerFleetSpec   `json:"spec,omitempty"`
	Status            ServerFleetStatus `json:"status,omitempty"`
}

// +kubebuilder:object:root=true

type ServerFleetList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []ServerFleet `json:"items"`
}

func init() {
	SchemeBuilder.Register(&ServerFleet{}, &ServerFleetList{})
}
