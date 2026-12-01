package main

import (
	"context"
	"log/slog"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	cp "github.com/InfinityZ25/nexus/services/internal/controlplane"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// developmentCatalog builds the in-memory Kubernetes API that replaces the
// cluster with --kube=false, seeded from --static-catalog when it is set.
func developmentCatalog(cfg config, log *slog.Logger) (*cp.DevCatalog, error) {
	var objects []client.Object
	if cfg.staticCatalog != "" {
		var err error
		if objects, err = cp.LoadStaticCatalog(cfg.staticCatalog, cfg.Namespace); err != nil {
			return nil, err
		}
	}
	var templates, servers, fleets int
	for _, object := range objects {
		switch object.(type) {
		case *api.ServerTemplate:
			templates++
		case *api.MinecraftServer:
			servers++
		case *api.ServerFleet:
			fleets++
		}
	}
	log.Warn("DEVELOPMENT MODE (--kube=false): no Kubernetes API, no leader election, an in-memory catalog, " +
		"and server tokens are accepted without a live MinecraftServer. Never expose this process to a network you do not control.")
	log.Info("loaded the static development catalog", "path", cfg.staticCatalog, "namespace", cfg.Namespace,
		"templates", templates, "servers", servers, "fleets", fleets)
	return cp.NewDevCatalog(cfg.Namespace, objects...)
}

// singleProcessLeader treats this process as the only replica: the leader-only
// workers start as soon as the catalog has synced.
func singleProcessLeader(log *slog.Logger) leaderCampaign {
	return func(ctx context.Context, run func(context.Context) error) error {
		log.Info("development mode runs the leader-only workers in this process")
		return run(ctx)
	}
}
