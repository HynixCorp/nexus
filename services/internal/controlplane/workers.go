package controlplane

import (
	"context"
	"errors"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"golang.org/x/sync/errgroup"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// UseCatalogCache supplies an informer-backed reader for frequent read-only catalog queries.
// Call it before starting the HTTP server or workers.
func (s *Service) UseCatalogCache(reader client.Reader) { s.catalog = reader }

// ReconcileCatalog removes projections for Kubernetes objects deleted while the service was offline.
func (s *Service) ReconcileCatalog(ctx context.Context) error {
	var saved []record[serverRecord]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		saved, err = scan[serverRecord](tx, servers, "")
		return err
	}); err != nil {
		return err
	}
	var live api.MinecraftServerList
	if err := s.kube.List(ctx, &live, client.InNamespace(s.config.Namespace)); err != nil {
		return err
	}
	present := make(map[string]string, len(live.Items))
	for _, server := range live.Items {
		present[server.Name] = string(server.UID)
	}
	for _, item := range saved {
		uid := item.value.KubeUID
		if uid == "" || present[item.id] == uid {
			continue
		}
		if _, found := present[item.id]; found && !item.value.Managed {
			// If an unmanaged fleet member was replaced with the same name, allow
			// the current object to become the authoritative projection.
			if err := s.finalizeDelete(ctx, item.id, uid); err != nil {
				return err
			}
			var replacement api.MinecraftServer
			key := client.ObjectKey{Name: item.id, Namespace: s.config.Namespace}
			if err := s.kube.Get(ctx, key, &replacement); err == nil {
				if err := s.observeServer(ctx, &replacement); err != nil {
					return err
				}
			} else if !kerrors.IsNotFound(err) {
				return err
			}
			continue
		}
		if err := s.finalizeDelete(ctx, item.id, uid); err != nil {
			return err
		}
	}
	return nil
}

// Run starts the independent reconciliation loops and blocks until canceled.
func (s *Service) Run(ctx context.Context) error {
	defer oldestWait.Set(0)
	group, ctx := errgroup.WithContext(ctx)
	if s.hosting != nil {
		group.Go(func() error { return s.poll(ctx, "world hosting", 2*time.Second, time.Minute, s.advanceHosting) })
	}
	if len(s.officialServers) > 0 {
		group.Go(func() error {
			return s.poll(ctx, "official servers", 15*time.Second, 30*time.Second, s.reconcileOfficialServers)
		})
	}
	group.Go(func() error {
		return s.poll(ctx, "session receipt expiration", time.Minute, 10*time.Second, s.pruneSessionReceipts)
	})
	if s.credentials != nil {
		queue := s.credentials.credentialQueue()
		context.AfterFunc(ctx, queue.ShutDown)
		defer queue.ShutDown()
		for range 2 {
			group.Go(func() error { return s.runCredentialWorker(ctx, queue) })
		}
		group.Go(func() error {
			return s.poll(ctx, "credential scan", time.Minute, 10*time.Second, s.rescanCredentials)
		})
	}
	group.Go(func() error {
		return s.poll(ctx, "pending MinecraftServer writes", 500*time.Millisecond, 30*time.Second, s.applyPending)
	})
	group.Go(func() error {
		return s.poll(ctx, "event publication", 250*time.Millisecond, 10*time.Second, s.flushEvents)
	})
	group.Go(func() error {
		return s.poll(ctx, "domain verification", 30*time.Second, time.Minute, s.verifyDomains)
	})
	if s.supporters != nil {
		group.Go(func() error {
			return s.poll(ctx, "supporter server quotas", time.Minute, 30*time.Second, s.reconcilePrivateGameSlots)
		})
	}
	group.Go(func() error {
		return s.poll(ctx, "invitation expiration", time.Minute, 10*time.Second, s.expireInvites)
	})
	group.Go(func() error {
		return s.poll(ctx, "matchmaking", time.Second, 5*time.Second, func(ctx context.Context) error {
			if !s.bus.Ready() {
				return nil
			}
			live, err := s.liveServers(ctx)
			if err != nil {
				return err
			}
			return s.assignTickets(ctx, live)
		})
	})
	group.Go(func() error {
		return s.poll(ctx, "fleet demand", 5*time.Second, 4*time.Second, func(ctx context.Context) error {
			if !s.bus.Ready() {
				return nil
			}
			return s.reconcileDemand(ctx)
		})
	})
	return group.Wait()
}

func (s *Service) poll(ctx context.Context, task string, interval, timeout time.Duration, run func(context.Context) error) error {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for ctx.Err() == nil {
		attempt, cancel := context.WithTimeout(ctx, timeout)
		err := run(attempt)
		cancel()
		if err != nil && !errors.Is(err, context.Canceled) {
			s.log.WarnContext(ctx, "background task will retry", "task", task, "error", err)
		}
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		}
	}
	return nil
}
