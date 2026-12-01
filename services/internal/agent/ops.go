package agent

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

// Snapshot uploads an offline data directory and returns the published snapshot reference.
func Snapshot(ctx context.Context, cfg Config, logger *slog.Logger) (api.SnapshotRef, error) {
	cfg.Snapshot = true
	store, err := configureSnapshots(ctx, cfg)
	if err != nil {
		return api.SnapshotRef{}, err
	}
	data, unlock, err := lockData(cfg.DataDir)
	if err != nil {
		return api.SnapshotRef{}, err
	}
	defer unlock()
	manifest, err := store.save(ctx, data, time.Now())
	if err != nil {
		return api.SnapshotRef{}, err
	}
	request, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := store.prune(request, manifest.Key); err != nil {
		logger.Warn("snapshot retention cleanup failed", "error", err)
	}
	return manifest.ref(), nil
}

// Restore overlays a validated snapshot onto an offline data directory.
func Restore(ctx context.Context, cfg Config, key, sha string, logger *slog.Logger) error {
	if sha != "" && !validSHA(sha) {
		return fmt.Errorf("--sha256 must be a hexadecimal SHA-256 digest")
	}
	cfg.Snapshot = true
	store, err := configureSnapshots(ctx, cfg)
	if err != nil {
		return err
	}
	if _, err := store.snapshotTime(key); err != nil {
		return err
	}
	data, unlock, err := lockData(cfg.DataDir)
	if err != nil {
		return err
	}
	defer unlock()
	manifest := snapshotManifest{Key: key, SHA256: sha}
	if latest, err := store.latest(ctx); err == nil && latest.Key == key {
		manifest = latest
		if sha != "" {
			manifest.SHA256 = sha
		}
	} else if err != nil && !errors.Is(err, errObjectMissing) {
		logger.Warn("could not read latest snapshot metadata", "error", err)
	}
	if manifest.SHA256 == "" {
		logger.Info("restoring historical snapshot with archive integrity checks", "key", key)
	}
	if err := store.restore(ctx, data, manifest); err != nil {
		return err
	}
	return markInitialized(data)
}
