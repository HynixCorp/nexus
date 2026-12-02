// Package v1alpha1 contains the Nexus CRDs (group nexus.jcedeno.us).
//
// +kubebuilder:object:generate=true
// +groupName=nexus.jcedeno.us
package v1alpha1

import (
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/runtime/schema"
)

var (
	// GroupVersion identifies the Nexus CRD API.
	GroupVersion = schema.GroupVersion{Group: "nexus.jcedeno.us", Version: "v1alpha1"}
	// SchemeBuilder collects the group's types as each types file registers them.
	SchemeBuilder = &schemeBuilder{}
	// AddToScheme adds every registered Nexus type to a scheme.
	AddToScheme = SchemeBuilder.AddToScheme
)

// schemeBuilder replaces controller-runtime's deprecated scheme.Builder so the API
// package depends only on apimachinery.
type schemeBuilder struct{ objects []runtime.Object }

// Register adds API types to the group. Types files call it from init.
func (b *schemeBuilder) Register(objects ...runtime.Object) {
	b.objects = append(b.objects, objects...)
}

// AddToScheme adds the registered types and the group's metav1 types to s.
func (b *schemeBuilder) AddToScheme(s *runtime.Scheme) error {
	s.AddKnownTypes(GroupVersion, b.objects...)
	metav1.AddToGroupVersion(s, GroupVersion)
	return nil
}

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

	// --- Agent -> operator handoff. The operator is the ONLY writer of .status; the agent only patches
	// these annotations on its own MinecraftServer and the operator folds them into status. ---

	// RFC3339 time of the last moment players were online (patched at most every 60s while players > 0).
	AnnotationLastActivity = "nexus.jcedeno.us/last-activity"
	// restoring | starting | ready | draining | stopping | uploading | stopped (agent's view of the process).
	AnnotationAgentState = "nexus.jcedeno.us/agent-state"
	// nexus.v1.GameState name without prefix: WAITING | STARTING | IN_GAME | ENDING (debounced 5s).
	AnnotationGameState = "nexus.jcedeno.us/game-state"
	// Online player count (debounced 5s).
	AnnotationPlayers = "nexus.jcedeno.us/players"
	// JSON-encoded SnapshotRef of the last successful upload.
	AnnotationLastSnapshot = "nexus.jcedeno.us/last-snapshot"
	// "true" when the game asked to be recycled (ephemeral servers): operator terminates after pod exit.
	AnnotationShutdownRequested = "nexus.jcedeno.us/shutdown-requested"

	// Current retirement ID, acknowledged after Paper closed admission with no players.
	AnnotationDrainAck = "nexus.jcedeno.us/drain-ack"

	// --- Operator/control plane -> agent ---

	// Unique ID of this drain and retirement attempt.
	AnnotationRetirementID = "nexus.jcedeno.us/retirement-id"
	// A matching retirement ID instructs the snapshot agent to stop and commit.
	AnnotationSaveRequest = "nexus.jcedeno.us/save-request"
	// "true" permits a runtime update during a match or with connected players.
	AnnotationForceUpdate = "nexus.jcedeno.us/force-update"
	// Extra joinable servers requested by the control plane, in addition to the fleet buffer.
	AnnotationFleetDemand = "nexus.jcedeno.us/demand"

	// "true" asks the agent/game to drain (stop accepting new games / players) before hibernation or scale-down.
	AnnotationDrainRequested = "nexus.jcedeno.us/drain-requested"
)
