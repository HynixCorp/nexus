package controlplane

import (
	"context"
	"errors"
	"sync"

	"k8s.io/client-go/tools/leaderelection"
)

// RunLeader campaigns for the supplied Lease and runs workers only while holding it.
// It cancels and joins the workers before returning on shutdown or lease loss.
func RunLeader(ctx context.Context, config leaderelection.LeaderElectionConfig, run func(context.Context) error) error {
	campaign, cancel := context.WithCancel(ctx)
	defer cancel()
	var workers sync.Mutex
	var workerErr error
	config.ReleaseOnCancel = false
	config.Callbacks = leaderelection.LeaderCallbacks{
		OnStartedLeading: func(leader context.Context) {
			workers.Lock()
			defer workers.Unlock()
			if leader.Err() == nil {
				workerErr = run(leader)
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
	if workerErr != nil && !errors.Is(workerErr, context.Canceled) {
		return workerErr
	}
	if ctx.Err() == nil {
		return errors.New("control-plane workers stopped or lost their leadership lease")
	}
	return nil
}
