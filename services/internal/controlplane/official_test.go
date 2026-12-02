package controlplane

import (
	"context"
	"fmt"
	"slices"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	coordination "k8s.io/api/coordination/v1"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	kubefake "k8s.io/client-go/kubernetes/fake"
	ktesting "k8s.io/client-go/testing"
	"k8s.io/client-go/tools/leaderelection"
	"k8s.io/client-go/tools/leaderelection/resourcelock"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestOfficialRealmReconciliation(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		ctx := t.Context()
		config := func(json string) error {
			must(t, s.UseOfficialServers(json))
			return s.reconcileOfficialServers(ctx)
		}
		list := func() []*v1.Server {
			got, err := s.ListServers(admin(t), connect.NewRequest(&v1.ListServersRequest{
				PublicOnly: true, OfficialOnly: true,
			}))
			must(t, err)
			return got.Msg.Servers
		}
		const initial = `{"network-survival":{"template":"survival","displayName":"Official World","settings":{"difficulty":"hard"}}}`
		must(t, config(initial))
		must(t, config(initial))
		realms := list()
		if len(realms) != 1 {
			t.Fatalf("expected one realm, got %v", realms)
		}
		first := realms[0]
		if first.OwnerUuid != "" || first.Slug != "network-survival" ||
			len(first.Hostnames) != 1 || first.Hostnames[0] != "network-survival.play.example.test" {
			t.Fatalf("official directory entry = %v", first)
		}
		cr := kubeServer(t, s, first.Id)
		if cr.Spec.Persistence.SnapshotPrefix != snapshotPrefix(first.Id) ||
			cr.Spec.Lifecycle.IdleTimeoutSeconds != 0 || !cr.Spec.Lifecycle.IdleTimeoutSecondsSet ||
			!cr.Spec.Lifecycle.MaxLifetimeSecondsSet || cr.Spec.OwnerUUID != "" ||
			cr.Annotations[workload.OfficialRealmAnnotation] != first.Slug || s.credentialRole(cr) != "server" {
			t.Fatalf("official workload not correctly configured: %+v", cr)
		}

		must(t, config(`{"network-survival":{"template":"survival","displayName":"Public Survival","memoryMB":2560,"idleTimeoutSeconds":180}}`))
		cr = kubeServer(t, s, first.Id)
		if cr.Spec.DisplayName != "Public Survival" || cr.Spec.MemoryMB != 2560 ||
			cr.Spec.Resources.Limits.Memory().Value() != 2560<<20 || cr.Spec.Settings["difficulty"] != "easy" ||
			cr.Spec.Lifecycle.IdleTimeoutSeconds != 180 || cr.Spec.Persistence.SnapshotPrefix != snapshotPrefix(first.Id) {
			t.Fatalf("realm settings or identity did not reconcile: %+v", cr.Spec)
		}
		cr.Status.Phase, cr.Status.Players = api.PhaseReady, 7
		must(t, s.kube.Status().Update(ctx, cr))
		must(t, s.observeServer(ctx, cr))
		if got := list()[0]; got.Id != first.Id || got.OnlinePlayers != 7 || got.Resources.GetMemoryMb() != 2560 {
			t.Fatalf("updated directory entry = %v", got)
		}

		must(t, config(`{}`))
		must(t, config(`{"network-survival":{"enabled":false}}`))
		if got := list(); len(got) != 1 || got[0].Id != first.Id {
			t.Fatalf("omitting or disabling the declaration changed the realm: %v", got)
		}
		_, err := s.DeleteServer(admin(t), connect.NewRequest(&v1.DeleteServerRequest{Id: first.Id}))
		code(t, err, connect.CodeFailedPrecondition)
		if err := config(`{"network-survival":{"delete":true,"expectedServerId":"different-id"}}`); err == nil {
			t.Fatal("accepted deletion with a mismatched incarnation")
		}
		if current := kubeServer(t, s, first.Id); current.Spec.Lifecycle.DesiredState != api.DesiredRunning {
			t.Fatalf("unexpected retirement: %v", current.Spec.Lifecycle.DesiredState)
		}

		deletion := fmt.Sprintf(`{"network-survival":{"delete":true,"expectedServerId":%q}}`, first.Id)
		must(t, config(deletion))
		if found := list(); len(found) != 1 || !slices.Contains(found[0].Tags, "retiring") {
			t.Fatalf("operator directory did not show the retiring realm: %v", found)
		}
		cr = kubeServer(t, s, first.Id)
		if cr.Spec.Lifecycle.DesiredState != api.DesiredTerminated {
			t.Fatalf("explicit deletion did not stage retirement: %v", cr.Spec.Lifecycle.DesiredState)
		}
		cr.Status.Phase = api.PhaseTerminated
		meta.SetStatusCondition(&cr.Status.Conditions, metav1.Condition{
			Type: conditionRetirementConfirmed, Status: metav1.ConditionTrue, ObservedGeneration: cr.Generation, Reason: "Test",
		})
		must(t, s.kube.Status().Update(ctx, cr))
		must(t, config(deletion))
		if len(list()) != 0 {
			t.Fatal("retired realm still listed")
		}
		must(t, s.store.Read(ctx, func(tx transaction) error {
			cleanup, found, err := get[snapshotCleanup](tx, snapshotCleanups, first.Id)
			if err == nil && (!found || cleanup.Prefix != snapshotPrefix(first.Id)) {
				t.Fatalf("expected cleanup for the original identity, got %+v", cleanup)
			}
			return err
		}))
		must(t, config(initial))
		recreated := list()[0]
		if recreated.Id == first.Id || recreated.Slug != first.Slug {
			t.Fatalf("new world reused the deleted identity: %v", recreated)
		}
		if err := config(deletion); err == nil {
			t.Fatal("old deletion declaration applied to a new incarnation")
		}
	})
}

func TestOfficialRealmRecoversLostResourceWithinSameIdentity(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		ctx := t.Context()
		must(t, s.UseOfficialServers(`{"persistent-world":{"template":"survival"}}`))
		must(t, s.reconcileOfficialServers(ctx))
		var record serverRecord
		must(t, s.store.Read(ctx, func(tx transaction) error {
			var err error
			record, err = tx.officialRealm("persistent-world")
			return err
		}))
		cr := kubeServer(t, s, record.Server.Id)
		cr.UID = "existing-world-uid"
		must(t, s.kube.Update(ctx, cr))
		must(t, s.observeServer(ctx, cr))
		must(t, s.kube.Delete(ctx, cr))
		must(t, s.reconcileOfficialServers(ctx))
		must(t, s.reconcileOfficialServers(ctx))
		recovered := kubeServer(t, s, cr.Name)
		if recovered.Spec.Persistence.SnapshotPrefix != cr.Spec.Persistence.SnapshotPrefix ||
			recovered.Annotations[workload.OfficialRecoveryAnnotation] != "true" {
			t.Fatalf("recovery did not require the original snapshot: %+v", recovered)
		}
		must(t, s.store.Read(ctx, func(tx transaction) error {
			_, found, err := tx.get(snapshotCleanups, cr.Name)
			if found {
				t.Fatal("resource loss scheduled world cleanup")
			}
			return err
		}))
	})
}

func TestOfficialReconciliationWaitsForLeader(t *testing.T) {
	s, _ := testService(t)
	must(t, s.UseOfficialServers(`{"one":{"template":"survival"}}`))
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	holder, seconds := "another-replica", int32(60)
	now := metav1.NewMicroTime(time.Now())
	lease := &coordination.Lease{
		ObjectMeta: metav1.ObjectMeta{Namespace: "nexus", Name: "realm-test"},
		Spec:       coordination.LeaseSpec{HolderIdentity: &holder, LeaseDurationSeconds: &seconds, AcquireTime: &now, RenewTime: &now},
	}
	kube := kubefake.NewClientset(lease)
	leaseReads := make(chan struct{}, 1)
	kube.PrependReactor("get", "leases", func(ktesting.Action) (bool, runtime.Object, error) {
		select {
		case leaseReads <- struct{}{}:
		default:
		}
		return false, nil, nil
	})
	done := make(chan error, 1)
	go func() {
		done <- RunLeader(ctx, leaderelection.LeaderElectionConfig{
			Lock: &resourcelock.LeaseLock{
				LeaseMeta: lease.ObjectMeta, Client: kube.CoordinationV1(),
				LockConfig: resourcelock.ResourceLockConfig{Identity: "contender"},
			},
			LeaseDuration: time.Second, RenewDeadline: 500 * time.Millisecond, RetryPeriod: 50 * time.Millisecond,
		}, s.Run)
	}()
	for range 2 {
		select {
		case <-leaseReads:
		case <-ctx.Done():
			t.Fatal("the follower did not attempt to acquire the lease")
		}
	}
	var servers api.MinecraftServerList
	must(t, s.kube.List(ctx, &servers, client.InNamespace("nexus")))
	if len(servers.Items) != 0 {
		t.Fatal("a follower created an official workload")
	}
	must(t, kube.CoordinationV1().Leases("nexus").Delete(ctx, lease.Name, metav1.DeleteOptions{}))
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for len(servers.Items) == 0 {
		select {
		case <-ticker.C:
			must(t, s.kube.List(ctx, &servers, client.InNamespace("nexus")))
		case <-ctx.Done():
			t.Fatal("the new leader did not create the official workload")
		}
	}
	cancel()
	must(t, <-done)
}
