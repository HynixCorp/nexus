package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"strconv"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/fields"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/watch"
	"k8s.io/client-go/dynamic"
	"k8s.io/client-go/rest"
)

const (
	annotationInterval = 5 * time.Second
	activityInterval   = 60 * time.Second
)

type serverResource struct {
	client dynamic.ResourceInterface
	name   string
}

func inClusterServer(cfg Config) (*serverResource, error) {
	config, err := rest.InClusterConfig()
	if errors.Is(err, rest.ErrNotInCluster) && os.Getenv("KUBERNETES_SERVICE_HOST") == "" {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if cfg.Identity.ServerId == "" {
		return nil, fmt.Errorf("NEXUS_SERVER_ID is required in Kubernetes")
	}
	namespace := cfg.Namespace
	if namespace == "" {
		raw, err := os.ReadFile("/var/run/secrets/kubernetes.io/serviceaccount/namespace")
		if err != nil {
			return nil, fmt.Errorf("read pod namespace: %w", err)
		}
		namespace = strings.TrimSpace(string(raw))
	}
	client, err := dynamic.NewForConfig(config)
	if err != nil {
		return nil, err
	}
	resource := api.GroupVersion.WithResource("minecraftservers")
	return &serverResource{client.Resource(resource).Namespace(namespace), cfg.Identity.ServerId}, nil
}

func (s *serverResource) patch(ctx context.Context, annotations map[string]string) error {
	body, err := json.Marshal(map[string]any{"metadata": map[string]any{"annotations": annotations}})
	if err != nil {
		return err
	}
	_, err = s.client.Patch(ctx, s.name, types.MergePatchType, body, metav1.PatchOptions{FieldManager: "nexus-agent"})
	return err
}

func (s *serverResource) watchDrain(ctx context.Context, logger *slog.Logger, onChange func(map[string]string)) {
	delay := time.Second
	for ctx.Err() == nil {
		if err := s.watchOnce(ctx, onChange); err != nil && ctx.Err() == nil {
			logger.Warn("MinecraftServer drain watch interrupted", "error", err)
		} else {
			delay = time.Second
		}
		timer := time.NewTimer(delay)
		select {
		case <-timer.C:
			delay = min(delay*2, 15*time.Second)
		case <-ctx.Done():
			timer.Stop()
		}
	}
}

func (s *serverResource) read(ctx context.Context) (*unstructured.Unstructured, error) {
	return s.client.Get(ctx, s.name, metav1.GetOptions{})
}
func (s *serverResource) watchOnce(ctx context.Context, onChange func(map[string]string)) error {
	readCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	obj, err := s.client.Get(readCtx, s.name, metav1.GetOptions{})
	cancel()
	if err != nil {
		return err
	}
	onChange(obj.GetAnnotations())
	timeout := int64(120)
	watchCtx, stopWatch := context.WithTimeout(ctx, 125*time.Second)
	defer stopWatch()
	stream, err := s.client.Watch(watchCtx, metav1.ListOptions{
		FieldSelector: fields.OneTermEqualSelector("metadata.name", s.name).String(), ResourceVersion: obj.GetResourceVersion(),
		TimeoutSeconds: &timeout,
	})
	if err != nil {
		return err
	}
	defer stream.Stop()
	for event := range stream.ResultChan() {
		switch event.Type {
		case watch.Modified, watch.Added:
			if obj, ok := event.Object.(*unstructured.Unstructured); ok && obj.GetName() == s.name {
				onChange(obj.GetAnnotations())
			}
		case watch.Deleted:
			onChange(map[string]string{api.AnnotationDrainRequested: "true"})
			return nil
		case watch.Error:
			return fmt.Errorf("MinecraftServer watch returned an error event")
		}
	}
	return nil
}

type annotations struct {
	patch                    func(context.Context, map[string]string) error
	log                      *slog.Logger
	applied                  map[string]string
	lastStatus, lastActivity time.Time
}

func (a *annotations) update(ctx context.Context, phase string, extra map[string]string, now time.Time, heartbeat *pb.ServerHeartbeatEvent) error {
	if a.patch == nil {
		return nil
	}
	patch := map[string]string{api.AnnotationAgentState: phase}
	for key, value := range extra {
		patch[key] = value
	}
	if heartbeat != nil && now.Sub(a.lastStatus) >= annotationInterval {
		state := heartbeat.GetHeartbeat()
		patch[api.AnnotationPlayers] = strconv.Itoa(len(state.GetPlayers()))
		patch[api.AnnotationGameState] = strings.TrimPrefix(state.GetGameState().String(), "GAME_STATE_")
	}
	var activity time.Time
	if heartbeat != nil && len(heartbeat.GetHeartbeat().GetPlayers()) > 0 {
		activity = heartbeat.GetAt().AsTime()
		if now.Sub(a.lastActivity) >= activityInterval {
			patch[api.AnnotationLastActivity] = activity.UTC().Format(time.RFC3339)
		}
	}
	for key, value := range patch {
		if a.applied[key] == value {
			delete(patch, key)
		}
	}
	if len(patch) == 0 {
		return nil
	}
	request, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if err := a.patch(request, patch); err != nil {
		return err
	}
	if _, players := patch[api.AnnotationPlayers]; players {
		a.lastStatus = now
	}
	if _, game := patch[api.AnnotationGameState]; game {
		a.lastStatus = now
	}
	if _, ok := patch[api.AnnotationLastActivity]; ok {
		a.lastActivity = now
	}
	for key, value := range patch {
		a.applied[key] = value
	}
	return nil
}

func (a *annotations) report(ctx context.Context, phase string, extra map[string]string, event *pb.ServerHeartbeatEvent) {
	if err := a.update(ctx, phase, extra, time.Now(), event); err != nil {
		a.log.Warn("could not patch MinecraftServer annotations", "phase", phase, "error", err)
	}
}
