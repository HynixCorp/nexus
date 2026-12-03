package controlplane

import (
	"context"
	"strings"
	"testing"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func TestCleanupChecksUncachedServerAndRequiresRecordedTarget(t *testing.T) {
	t.Parallel()
	replacement := credentialServer("srv-existing", api.KindPersistent, api.PersistenceSnapshot)
	s, _ := testService(t, replacement)
	empty, _ := testService(t)
	s.UseCatalogCache(empty.kube)
	s.UseSnapshotCleanup(SnapshotTarget{Bucket: "new-bucket"}, func(context.Context, SnapshotTarget, string) error {
		t.Error("unsafe storage purge")
		return nil
	})
	for _, row := range []snapshotCleanup{
		{ServerID: replacement.Name, Prefix: snapshotPrefix(replacement.Name), Target: SnapshotTarget{Bucket: "old-bucket"}},
		{ServerID: "srv-missing-target", Prefix: snapshotPrefix("srv-missing-target")},
	} {
		must(t, s.store.Write(t.Context(), func(tx transaction) error {
			return put(tx, snapshotCleanups, row.ServerID, cleanupPending, row)
		}))
	}
	if err := s.cleanupSnapshots(t.Context()); err == nil {
		t.Fatal("unsafe cleanups must surface a retry error")
	}
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		rows, err := scan[snapshotCleanup](tx, snapshotCleanups, cleanupPending)
		if err == nil && (len(rows) != 2 || !strings.Contains(rows[0].value.LastError, "still exists") ||
			!strings.Contains(rows[1].value.LastError, "original snapshot storage is unknown")) {
			t.Errorf("unsafe cleanups were not kept pending with reasons: %+v", rows)
		}
		return err
	}))
}

func TestDeletingReplacedServerDoesNotQueueItsSharedPrefix(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	s.UseSnapshotCleanup(SnapshotTarget{Bucket: "worlds"}, nil)
	world := create(t, s, ownerID, "Original", v1.Visibility_VISIBILITY_PUBLIC)
	original := kubeServer(t, s, world.Id)
	// The stored record identifies the vanished incarnation after a CR replacement.
	original.UID = "original"
	must(t, s.observeServer(t.Context(), original))
	must(t, s.kube.Delete(t.Context(), original))
	replacement := credentialServer(world.Id, api.KindPersistent, api.PersistenceSnapshot)
	replacement.Spec.Persistence.SnapshotPrefix = snapshotPrefix(world.Id)
	must(t, s.kube.Create(t.Context(), replacement))
	_, err := s.DeleteServer(lobby(t), connect.NewRequest(&v1.DeleteServerRequest{Id: world.Id, ActorUuid: ownerID}))
	must(t, err)
	must(t, s.applyOperation(t.Context(), world.Id))
	must(t, s.kube.Get(t.Context(), client.ObjectKeyFromObject(replacement), &api.MinecraftServer{}))
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		_, found, err := get[snapshotCleanup](tx, snapshotCleanups, world.Id)
		if found {
			t.Error("deletion queued a prefix shared with the replacement")
		}
		return err
	}))
}

func TestCleanupProtectsRenamedWorld(t *testing.T) {
	const original = "srv-original"
	cleanup := snapshotCleanup{ServerID: original, Prefix: snapshotPrefix(original), Target: SnapshotTarget{Bucket: "worlds"}}
	for _, source := range []string{"spec", "template", "last snapshot"} {
		t.Run(source, func(t *testing.T) {
			cr := credentialServer("restored-world", api.KindPersistent, api.PersistenceSnapshot)
			template := survivalTemplate()
			template.Name = "recovery"
			cr.Spec.TemplateRef = template.Name
			switch source {
			case "spec":
				cr.Spec.Persistence.SnapshotPrefix = cleanup.Prefix
			case "template":
				template.Spec.Persistence.SnapshotPrefix = cleanup.Prefix + "nested"
			case "last snapshot":
				cr.Status.LastSnapshot = &api.SnapshotRef{Key: cleanup.Prefix + "snapshots/committed.tar.zst"}
			}
			s, _ := testService(t, cr, template)
			purged := false
			s.UseSnapshotCleanup(cleanup.Target, func(context.Context, SnapshotTarget, string) error {
				purged = true
				return nil
			})
			if err := s.purgeSnapshot(t.Context(), cleanup); err == nil || purged {
				t.Fatal("cleanup reached archives referenced by a live world")
			}
			must(t, s.kube.Delete(t.Context(), cr))
			must(t, s.purgeSnapshot(t.Context(), cleanup))
			if !purged {
				t.Fatal("cleanup did not resume after the reference was removed")
			}
		})
	}
}
