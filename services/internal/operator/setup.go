package operator

import (
	"context"
	"fmt"
	"os"
	"strconv"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/agent"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/builder"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/controller"
	"sigs.k8s.io/controller-runtime/pkg/predicate"
	"sigs.k8s.io/controller-runtime/pkg/reconcile"
)

// Setup registers independent server, fleet and template controllers with the manager.
func Setup(mgr ctrl.Manager, pods PodConfig, workers int) error {
	// The chart sets these with the matching control-plane settings.
	for name, target := range map[string]*bool{
		"NEXUS_NATS_PER_SERVER": &pods.PerServerNATS,
		"NEXUS_HOSTING":         &pods.Hosting,
	} {
		if value, set := os.LookupEnv(name); set {
			enabled, err := strconv.ParseBool(value)
			if err != nil {
				return fmt.Errorf("invalid %s: %w", name, err)
			}
			*target = enabled
		}
	}
	for _, name := range []string{"NEXUS_PAPER_MODERATION", "NEXUS_MODERATION_OFFICIAL_SERVERS"} {
		if value, set := os.LookupEnv(name); set {
			enabled, err := strconv.ParseBool(value)
			if err != nil {
				return fmt.Errorf("invalid %s: %w", name, err)
			}
			pods.DisableOfficialModeration = !enabled
		}
	}
	if configured, set := os.LookupEnv("NEXUS_SOURCE_URL"); set {
		pods.SourceURL = configured
	}
	opts := controller.Options{MaxConcurrentReconciles: workers}
	events := mgr.GetEventRecorder("nexus-operator")
	reader, err := agent.ManifestReader(context.Background(), pods.S3Endpoint, pods.S3Region)
	if err != nil {
		return err
	}
	server := &ServerReconciler{Manifest: reader, Client: mgr.GetClient(), Reader: mgr.GetAPIReader(), PodConfig: pods, Events: events}
	if err := ctrl.NewControllerManagedBy(mgr).For(&api.MinecraftServer{}).Owns(&core.Pod{}).Owns(&core.ServiceAccount{}).Owns(&rbac.Role{}).Owns(&rbac.RoleBinding{}).WithOptions(opts).Complete(server); err != nil {
		return err
	}
	fleet := &FleetReconciler{Events: events, Client: mgr.GetClient(), Reader: mgr.GetAPIReader()}
	if err := ctrl.NewControllerManagedBy(mgr).For(&api.ServerFleet{}).Owns(&api.MinecraftServer{}).WithOptions(opts).Complete(fleet); err != nil {
		return err
	}
	return ctrl.NewControllerManagedBy(mgr).For(&api.ServerTemplate{}, builder.WithPredicates(predicate.GenerationChangedPredicate{})).WithOptions(opts).Complete(reconcile.Func(func(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
		t := &api.ServerTemplate{}
		if err := mgr.GetClient().Get(ctx, req.NamespacedName, t); err != nil {
			return ctrl.Result{}, client.IgnoreNotFound(err)
		}
		if err := validateTemplate(t); err != nil {
			events.Eventf(t, nil, core.EventTypeWarning, "InvalidTemplate", "Validate", "%s", err)
		} else {
			events.Eventf(t, nil, core.EventTypeNormal, "ValidTemplate", "Validate", "Template generation %d is valid", t.Generation)
		}
		return ctrl.Result{}, nil
	}))
}
