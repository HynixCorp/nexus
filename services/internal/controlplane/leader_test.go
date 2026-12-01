package controlplane

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/client-go/kubernetes/fake"
	kubetesting "k8s.io/client-go/testing"
	"k8s.io/client-go/tools/leaderelection"
	"k8s.io/client-go/tools/leaderelection/resourcelock"
)

func TestLeaderCampaignsAgainAfterLeaseLoss(t *testing.T) {
	t.Parallel()
	kube := fake.NewClientset()
	var failRenewals atomic.Bool
	kube.PrependReactor("update", "leases", func(kubetesting.Action) (bool, runtime.Object, error) {
		if failRenewals.Load() {
			return true, nil, errors.New("lease writes unavailable")
		}
		return false, nil, nil
	})
	config := leaderelection.LeaderElectionConfig{
		Lock: &resourcelock.LeaseLock{
			LeaseMeta:  metav1.ObjectMeta{Namespace: "nexus", Name: "controlplane"},
			Client:     kube.CoordinationV1(),
			LockConfig: resourcelock.ResourceLockConfig{Identity: "test"},
		},
		LeaseDuration: time.Second, RenewDeadline: 300 * time.Millisecond, RetryPeriod: 50 * time.Millisecond,
	}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	started, stopped := make(chan struct{}, 1), make(chan struct{}, 1)
	done := make(chan error, 1)
	go func() {
		done <- RunLeader(ctx, config, func(leader context.Context) error {
			started <- struct{}{}
			<-leader.Done()
			stopped <- struct{}{}
			return leader.Err()
		})
	}()
	await := func(want <-chan struct{}, name string) {
		t.Helper()
		select {
		case <-want:
		case err := <-done:
			t.Fatalf("leadership loop exited waiting for %s: %v", name, err)
		case <-ctx.Done():
			t.Fatalf("timed out waiting for %s", name)
		}
	}
	await(started, "first term")
	failRenewals.Store(true)
	await(stopped, "worker shutdown")
	failRenewals.Store(false)
	await(started, "new term")
	cancel()
	must(t, <-done)
}
