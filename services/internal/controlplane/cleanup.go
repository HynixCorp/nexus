package controlplane

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	cleanupPending = "pending"
	cleanupDone    = "done"
	// cleanupRetention keeps completed cleanups visible to operators.
	cleanupRetention = 30 * 24 * time.Hour
	cleanupMaxDelay  = time.Hour
)

// snapshotCleanup is the durable record of one deleted world's storage purge.
// It is written in the transaction that removes the server and stays pending
// until every object version beneath the prefix is confirmed gone.
type snapshotCleanup struct {
	ServerID    string         `json:"server_id"`
	Prefix      string         `json:"prefix"`
	Target      SnapshotTarget `json:"target,omitzero"`
	RequestedAt time.Time      `json:"requested_at"`
	Attempts    int            `json:"attempts,omitempty"`
	LastError   string         `json:"last_error,omitempty"`
	NextAttempt time.Time      `json:"next_attempt,omitzero"`
	CompletedAt time.Time      `json:"completed_at,omitzero"`
}

// UseSnapshotCleanup configures the object store new worlds are created in and
// the function that purges a deleted world's prefix. Cleanup requires both
// the configured purger and the original storage target recorded on the row.
func (s *Service) UseSnapshotCleanup(target SnapshotTarget, purge SnapshotPurgeFunc) {
	s.snapshotTarget, s.purgeSnapshots = target, purge
}

// queueSnapshotCleanup records that an explicitly deleted world's archives must
// be purged. The prefix must be the one derived from the immutable server ID.
func (s *Service) queueSnapshotCleanup(tx transaction, record serverRecord) error {
	id := record.Server.Id
	if record.SnapshotPrefix != snapshotPrefix(id) {
		return nil
	}
	return put(tx, snapshotCleanups, id, cleanupPending, snapshotCleanup{
		ServerID: id, Prefix: record.SnapshotPrefix, Target: record.SnapshotTarget, RequestedAt: s.now(),
	})
}

// snapshotPrefix is the storage incarnation of a world: its ID is never reissued.
func snapshotPrefix(id string) string { return "servers/" + id + "/" }

// RunSnapshotCleanup purges the storage of deleted worlds until canceled.
func (s *Service) RunSnapshotCleanup(ctx context.Context) error {
	return s.poll(ctx, "snapshot cleanup", 30*time.Second, 10*time.Minute, s.cleanupSnapshots)
}

// cleanupSnapshots attempts every due cleanup once and prunes old completed ones.
func (s *Service) cleanupSnapshots(ctx context.Context) error {
	var pendingRows, done []record[snapshotCleanup]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		if pendingRows, err = scan[snapshotCleanup](tx, snapshotCleanups, cleanupPending); err != nil {
			return err
		}
		done, err = scan[snapshotCleanup](tx, snapshotCleanups, cleanupDone)
		return err
	}); err != nil {
		return err
	}
	now := s.now()
	var failures []error
	for _, item := range pendingRows {
		if ctx.Err() != nil {
			break
		}
		if item.value.NextAttempt.After(now) {
			continue
		}
		if err := s.cleanupSnapshot(ctx, item.value); err != nil {
			failures = append(failures, fmt.Errorf("server %s: %w", item.id, err))
		}
	}
	for _, item := range done {
		if now.Sub(item.value.CompletedAt) < cleanupRetention {
			continue
		}
		if err := s.store.Write(ctx, func(tx transaction) error { return tx.remove(snapshotCleanups, item.id) }); err != nil {
			failures = append(failures, err)
		}
	}
	return errors.Join(failures...)
}

func (s *Service) cleanupSnapshot(ctx context.Context, cleanup snapshotCleanup) error {
	purgeErr := s.purgeSnapshot(ctx, cleanup)
	if ctx.Err() != nil {
		// A shutdown or lost lease is not evidence about the store. Retry later.
		return ctx.Err()
	}
	record, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	err := s.store.Write(record, func(tx transaction) error {
		current, found, err := get[snapshotCleanup](tx, snapshotCleanups, cleanup.ServerID)
		if err != nil || !found || !current.CompletedAt.IsZero() {
			return err
		}
		now := s.now()
		current.Attempts++
		if purgeErr == nil {
			current.LastError, current.NextAttempt, current.CompletedAt = "", time.Time{}, now
			return put(tx, snapshotCleanups, cleanup.ServerID, cleanupDone, current)
		}
		message := purgeErr.Error()
		current.LastError = message[:min(len(message), 512)]
		delay := cleanupMaxDelay
		if current.Attempts < 7 {
			delay = min(cleanupMaxDelay, time.Minute<<(current.Attempts-1))
		}
		current.NextAttempt = now.Add(delay)
		return put(tx, snapshotCleanups, cleanup.ServerID, cleanupPending, current)
	})
	return errors.Join(purgeErr, err)
}

func (s *Service) purgeSnapshot(ctx context.Context, cleanup snapshotCleanup) error {
	if cleanup.Prefix != snapshotPrefix(cleanup.ServerID) {
		return errors.New("snapshot prefix does not belong to this server")
	}
	// The prefix is only purged while no server uses the ID. IDs are not
	// reissued, so a live record here means the deletion did not complete.
	inUse := false
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		_, inUse, err = tx.get(servers, cleanup.ServerID)
		return err
	}); err != nil {
		return err
	}
	if inUse {
		return errors.New("server ID is still in use")
	}
	if cleanup.Target.Bucket == "" {
		return errors.New("original snapshot storage is unknown; record the verified target before retrying")
	}
	if s.purgeSnapshots == nil {
		return errors.New("snapshot cleanup storage is not configured")
	}
	attempt, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
	// A recovery CR can use another name and inherit its archive path from a template.
	var live api.MinecraftServerList
	namespace := client.InNamespace(s.config.Namespace)
	if err := s.kube.List(attempt, &live, namespace); err != nil {
		return fmt.Errorf("verify live MinecraftServers: %w", err)
	}
	var templates api.ServerTemplateList
	if len(live.Items) != 0 {
		if err := s.kube.List(attempt, &templates, namespace); err != nil {
			return fmt.Errorf("verify snapshot template prefixes: %w", err)
		}
	}
	defaults := make(map[string]string, len(templates.Items))
	for _, template := range templates.Items {
		defaults[template.Name] = template.Spec.Persistence.SnapshotPrefix
	}
	for _, cr := range live.Items {
		if cr.Name == cleanup.ServerID {
			return errors.New("a MinecraftServer still exists with this ID")
		}
		prefix := cmp.Or(cr.Spec.Persistence.SnapshotPrefix, defaults[cr.Spec.TemplateRef], snapshotPrefix(cr.Name))
		prefix = strings.TrimSuffix(prefix, "/") + "/"
		if strings.HasPrefix(prefix, cleanup.Prefix) || strings.HasPrefix(cleanup.Prefix, prefix) ||
			cr.Status.LastSnapshot != nil && strings.HasPrefix(cr.Status.LastSnapshot.Key, cleanup.Prefix) {
			return fmt.Errorf("MinecraftServer %s still references this storage prefix", cr.Name)
		}
	}
	return s.purgeSnapshots(attempt, cleanup.Target, cleanup.Prefix)
}
