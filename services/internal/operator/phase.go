package operator

import (
	"encoding/json"
	"strconv"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func podCondition(p *core.Pod, kind core.PodConditionType) bool {
	if p != nil {
		for _, c := range p.Status.Conditions {
			if c.Type == kind {
				return c.Status == core.ConditionTrue
			}
		}
	}
	return false
}
func podFailure(p *core.Pod) string {
	if p.Status.Phase == core.PodFailed {
		if p.Status.Reason != "" {
			return p.Status.Reason
		}
		return "pod failed"
	}
	for _, c := range p.Status.ContainerStatuses {
		if c.State.Waiting != nil && c.State.Waiting.Reason == "CrashLoopBackOff" {
			return "CrashLoopBackOff"
		}
	}
	return ""
}
func observedPhase(s *api.MinecraftServer, p *core.Pod) api.ServerPhase {
	if p == nil {
		return api.PhasePending
	}
	if podFailure(p) != "" {
		return api.PhaseFailed
	}
	if p.DeletionTimestamp != nil {
		return api.PhaseStopping
	}
	if p.Status.Phase == core.PodSucceeded {
		return api.PhaseTerminated
	}
	a := s.Annotations
	if a[api.AnnotationDrainRequested] == "true" {
		return api.PhaseDraining
	}
	switch a[api.AnnotationAgentState] {
	case "restoring":
		return api.PhaseRestoring
	case "draining":
		return api.PhaseDraining
	case "uploading":
		return api.PhaseHibernating
	case "stopping", "stopped":
		return api.PhaseStopping
	}
	if podCondition(p, core.PodReady) {
		return api.PhaseReady
	}
	if p.Status.Phase == core.PodRunning || a[api.AnnotationAgentState] == "starting" {
		return api.PhaseStarting
	}
	return api.PhasePending
}

func snapshot(s *api.MinecraftServer) *api.SnapshotRef {
	var ref api.SnapshotRef
	if json.Unmarshal([]byte(s.Annotations[api.AnnotationLastSnapshot]), &ref) == nil && ref.Key != "" && (s.Status.LastSnapshot == nil || !ref.Time.Before(&s.Status.LastSnapshot.Time)) {
		return &ref
	}
	return s.Status.LastSnapshot
}
func timestamp(now time.Time) *metav1.Time {
	t := metav1.NewTime(now.UTC().Truncate(time.Second))
	return &t
}

func observedStatus(s *api.MinecraftServer, p *core.Pod, now time.Time) api.MinecraftServerStatus {
	status := *s.Status.DeepCopy()
	status.PodName = ""
	status.PodIP = ""
	status.NodeName = ""
	status.Port = 0
	status.Players = 0
	status.GameState = ""
	status.ObservedGeneration = s.Generation
	status.LastSnapshot = snapshot(s)
	if p != nil {
		status.PodName = p.Name
		status.PodIP = p.Status.PodIP
		status.NodeName = p.Spec.NodeName
		status.Port = 25565
		if !p.CreationTimestamp.IsZero() && !status.StartedTime.Equal(&p.CreationTimestamp) {
			status.StartedTime = p.CreationTimestamp.DeepCopy()
			status.ReadyTime = nil
		}
		if status.StartedTime == nil {
			status.StartedTime = timestamp(now)
		}
		if podCondition(p, core.PodReady) && status.ReadyTime == nil {
			status.ReadyTime = timestamp(now)
		}
		if players, err := strconv.ParseInt(s.Annotations[api.AnnotationPlayers], 10, 32); err == nil && players >= 0 {
			status.Players = int32(players)
		} else {
			status.Players = s.Status.Players
		}
		status.GameState = s.Annotations[api.AnnotationGameState]
	}
	if t, err := time.Parse(time.RFC3339, s.Annotations[api.AnnotationLastActivity]); err == nil && (status.LastActivityTime == nil || t.After(status.LastActivityTime.Time)) {
		status.LastActivityTime = timestamp(t)
	}
	return status
}

func setCondition(cs *[]metav1.Condition, kind string, value bool, reason, msg string, gen int64, now time.Time) {
	b := metav1.ConditionFalse
	if value {
		b = metav1.ConditionTrue
	}
	meta.SetStatusCondition(cs, metav1.Condition{Type: kind, Status: b, Reason: reason, Message: msg, ObservedGeneration: gen, LastTransitionTime: *timestamp(now)})
}

func runPolicy(p *core.Pod, st api.MinecraftServerStatus, now time.Time, lifetimeWaitForEmpty bool) (due bool, next time.Duration, requiresEmpty bool) {
	if p == nil || len(p.Spec.Containers) == 0 {
		return
	}
	var idle, life time.Duration
	for _, e := range p.Spec.Containers[0].Env {
		n, _ := strconv.ParseInt(e.Value, 10, 32)
		switch e.Name {
		case "NEXUS_IDLE_TIMEOUT_SECONDS":
			idle = time.Duration(n) * time.Second
		case "NEXUS_MAX_LIFETIME_SECONDS":
			life = time.Duration(n) * time.Second
		}
	}
	var deadline time.Time
	if life > 0 && st.StartedTime != nil && (!lifetimeWaitForEmpty || st.Players == 0) {
		deadline = st.StartedTime.Add(life)
		requiresEmpty = lifetimeWaitForEmpty
	}
	kind := api.ServerKind(p.Labels[api.LabelKind])
	if idle > 0 && (kind == api.KindPersistent || kind == api.KindCustomGame) && st.ReadyTime != nil && st.Players == 0 {
		last := st.ReadyTime.Time
		if st.LastActivityTime != nil && st.LastActivityTime.After(last) {
			last = st.LastActivityTime.Time
		}
		d := last.Add(idle)
		if deadline.IsZero() || d.Before(deadline) {
			deadline = d
			requiresEmpty = true
		}
	}
	if deadline.IsZero() {
		return
	}
	return !now.Before(deadline), deadline.Sub(now), requiresEmpty
}
