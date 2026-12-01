package v1alpha1

import (
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

// +kubebuilder:validation:Enum=static;vultr;linode
type NodeProvider string

const (
	ProviderStatic NodeProvider = "static" // owned dedicated machines, never provisioned
	ProviderVultr  NodeProvider = "vultr"
	ProviderLinode NodeProvider = "linode"
)

type NodeBootstrap struct {
	// k3s server URL agents join (reachable over the overlay network).
	JoinURL string `json:"joinURL,omitempty"`
	// Secret holding key "token" (k3s node token).
	TokenSecretRef corev1.LocalObjectReference `json:"tokenSecretRef,omitempty"`
	// Overlay network: "tailscale" (auth key in secret key "tailscaleAuthKey") or "wireguard".
	// +kubebuilder:default=tailscale
	Network string `json:"network,omitempty"`
	// k3s version, e.g. "v1.34.2+k3s1".
	K3sVersion string `json:"k3sVersion,omitempty"`
}

type NodePoolSpec struct {
	Provider NodeProvider `json:"provider"`
	// Provider region, e.g. "ewr", "fra" (vultr) / "us-east", "eu-central" (linode).
	Region string `json:"region,omitempty"`
	// Provider plan/type, e.g. "vhp-4c-8gb-amd" / "g6-dedicated-4".
	Plan  string `json:"plan,omitempty"`
	Image string `json:"image,omitempty"`
	// +kubebuilder:validation:Minimum=0
	MinNodes int32 `json:"minNodes,omitempty"`
	// +kubebuilder:validation:Minimum=0
	MaxNodes int32 `json:"maxNodes"`
	// Allocatable memory per node used for bin-packing estimates.
	NodeMemoryMB int32 `json:"nodeMemoryMB,omitempty"`
	// Used for cost-aware pool selection (cheapest pool that satisfies placement wins).
	HourlyCostMilliUSD int32             `json:"hourlyCostMilliUSD,omitempty"`
	Labels             map[string]string `json:"labels,omitempty"`
	Taints             []corev1.Taint    `json:"taints,omitempty"`
	// Remove a node after it has been empty (no game pods) this long.
	// +kubebuilder:default=600
	ScaleDownAfterSeconds int32 `json:"scaleDownAfterSeconds,omitempty"`
	// Secret with provider API credentials (key "apiToken").
	CredentialsSecretRef corev1.LocalObjectReference `json:"credentialsSecretRef,omitempty"`
	Bootstrap            NodeBootstrap               `json:"bootstrap,omitempty"`
}

type PoolNode struct {
	Name       string       `json:"name"`
	ProviderID string       `json:"providerID,omitempty"`
	PublicIP   string       `json:"publicIP,omitempty"`
	State      string       `json:"state,omitempty"` // provisioning|joining|ready|draining|deleting
	CreatedAt  metav1.Time  `json:"createdAt,omitempty"`
	EmptySince *metav1.Time `json:"emptySince,omitempty"`
}

type NodePoolStatus struct {
	Nodes              []PoolNode         `json:"nodes,omitempty"`
	ReadyNodes         int32              `json:"readyNodes,omitempty"`
	Conditions         []metav1.Condition `json:"conditions,omitempty"`
	ObservedGeneration int64              `json:"observedGeneration,omitempty"`
}

// +kubebuilder:object:root=true
// +kubebuilder:subresource:status
// +kubebuilder:resource:scope=Cluster,shortName=np,categories=nexus
// +kubebuilder:printcolumn:name="Provider",type=string,JSONPath=`.spec.provider`
// +kubebuilder:printcolumn:name="Region",type=string,JSONPath=`.spec.region`
// +kubebuilder:printcolumn:name="Ready",type=integer,JSONPath=`.status.readyNodes`
// +kubebuilder:printcolumn:name="Max",type=integer,JSONPath=`.spec.maxNodes`

// NodePool describes a group of nodes: owned dedicated machines (static) or on-demand cloud VMs.
type NodePool struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`
	Spec              NodePoolSpec   `json:"spec,omitempty"`
	Status            NodePoolStatus `json:"status,omitempty"`
}

// +kubebuilder:object:root=true

type NodePoolList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []NodePool `json:"items"`
}

func init() {
	SchemeBuilder.Register(&NodePool{}, &NodePoolList{})
}
