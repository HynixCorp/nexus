package controlplane

import (
	"context"
	"errors"
	"sync"

	"k8s.io/client-go/tools/leaderelection"
)

// RunLeader campaigns for the supplied Lease and runs workers only while holding it.
// It joins the workers when the lease is lost, then campaigns again while ctx is live.
func RunLeader(ctx context.Context, config leaderelection.LeaderElectionConfig, run func(context.Context) error) error {
	for ctx.Err() == nil {
		if err := runLeaderTerm(ctx, config, run); err != nil {
			return err
		}
	}
	return nil
}

func runLeaderTerm(ctx context.Context, config leaderelection.LeaderElectionConfig, run func(context.Context) error) error {
	campaign, cancel := context.WithCancel(ctx)
	defer cancel()
	var workers sync.Mutex
	var workerErr error
	stopped := false
	config.ReleaseOnCancel = false
	config.Callbacks = leaderelection.LeaderCallbacks{
		OnStartedLeading: func(leader context.Context) {
			workers.Lock()
			defer workers.Unlock()
			if !stopped && leader.Err() == nil {
				err := run(leader)
				if leader.Err() == nil {
					workerErr = err
				}
				cancel()
			}
		},
		OnStoppedLeading: func() {},
	}
	elector, err := leaderelection.NewLeaderElector(config)
	if err != nil {
		return err
	}
	elector.Run(campaign)
	cancel()
	workers.Lock()
	defer workers.Unlock()
	stopped = true
	if workerErr != nil && !errors.Is(workerErr, context.Canceled) {
		return workerErr
	}
	return nil
}
