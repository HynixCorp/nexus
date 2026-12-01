// Package v1alpha1 contains the Nexus CRDs (group nexus.jcedeno.us).
//
// +kubebuilder:object:generate=true
// +groupName=nexus.jcedeno.us
package v1alpha1

import (
	"k8s.io/apimachinery/pkg/runtime/schema"
	"sigs.k8s.io/controller-runtime/pkg/scheme"
)

var (
	GroupVersion  = schema.GroupVersion{Group: "nexus.jcedeno.us", Version: "v1alpha1"}
	SchemeBuilder = &scheme.Builder{GroupVersion: GroupVersion}
	AddToScheme   = SchemeBuilder.AddToScheme
)

// Well-known labels, annotations and taints shared by operator, control plane, agent and autoscaler.
const (
	LabelServerID = "nexus.jcedeno.us/server-id"
	LabelKind     = "nexus.jcedeno.us/kind"
	LabelGameType = "nexus.jcedeno.us/game-type"
	LabelFleet    = "nexus.jcedeno.us/fleet"
	LabelOwner    = "nexus.jcedeno.us/owner"
	// Node label: "dedicated" (owned hardware, preferred) or "burst" (cloud VM, tainted).
	LabelNodePool  = "nexus.jcedeno.us/pool"
	LabelNodeGroup = "nexus.jcedeno.us/node-pool" // NodePool CR name that created the node
	LabelRegion    = "topology.kubernetes.io/region"

	TaintBurst = "nexus.jcedeno.us/burst" // value "true", effect NoSchedule

	// Annotation set by the agent/control plane to request a graceful hibernate/drain.
	AnnotationDrainRequested = "nexus.jcedeno.us/drain-requested"
	// Annotation updated on each activity (players online) for idle tracking.
	AnnotationLastActivity = "nexus.jcedeno.us/last-activity"
)
