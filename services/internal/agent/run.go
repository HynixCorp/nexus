package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net/url"
	"os"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"golang.org/x/sys/unix"
)

const initialized = internalPrefix + "initialized"

type runtime struct {
	cfg        Config
	data       *os.Root
	store      snapshots
	service    *localService
	report     annotations
	metrics    *metrics
	log        *slog.Logger
	lastBackup map[string]string
}

// Run prepares the world, supervises Paper and performs a graceful shutdown when ctx is canceled.
func Run(ctx context.Context, cfg Config, cmd []string, forward <-chan os.Signal, logger *slog.Logger) error {
	if len(cmd) == 0 {
		return fmt.Errorf("a Paper command is required")
	}
	cluster, err := inClusterServer(cfg)
	if err != nil {
		return fmt.Errorf("configure Kubernetes client: %w", err)
	}
	address, err := podAddress(ctx, cfg, cluster != nil)
	if err != nil {
		return err
	}
	workers, cancelWorkers := context.WithCancel(context.WithoutCancel(ctx))
	defer cancelWorkers()
	bus, err := connectEvents(ctx, cfg, logger)
	if err != nil {
		return err
	}
	service := newLocal(cfg, address, bus)
	if bus != nil {
		defer bus.conn.Close()
		go bus.serveHeartbeats(workers, service.event)
		go bus.serveMatches(workers)
	}
	metrics := newMetrics(service)
	closeEndpoints, err := startEndpoints(service, metrics, logger)
	if err != nil {
		return err
	}
	defer closeEndpoints()
	r := runtime{
		cfg: cfg, service: service, metrics: metrics, log: logger,
		report: annotations{log: logger, applied: make(map[string]string)},
	}
	if cluster != nil {
		r.report.patch = cluster.patch
		go cluster.watchDrain(workers, logger, service.setDrain)
	}
	r.report.report(ctx, "restoring", nil, nil)
	data, unlock, err := lockData(cfg.DataDir)
	if err != nil {
		return err
	}
	defer unlock()
	r.data = data
	store, err := configureSnapshots(ctx, cfg)
	if err != nil {
		return err
	}
	r.store = store
	prepareCtx, cancelPrepare := context.WithTimeout(ctx, 15*time.Minute)
	err = r.prepare(prepareCtx)
	cancelPrepare()
	if err != nil {
		return fmt.Errorf("prepare Paper: %w", err)
	}
	if err := ctx.Err(); err != nil {
		return err
	}

	r.report.report(ctx, "starting", nil, nil)
	if err := ctx.Err(); err != nil {
		return err
	}
	service.active.Store(true)
	paper, err := startPaper(cfg, cmd)
	if err != nil {
		return fmt.Errorf("start Paper: %w", err)
	}
	defer service.active.Store(false)
	return r.supervise(ctx, paper, forward)
}

func (r *runtime) prepare(ctx context.Context) error {
	restored := false
	if r.cfg.Snapshot {
		info, err := r.data.Lstat(initialized)
		switch {
		case err == nil:
			if !info.Mode().IsRegular() {
				return fmt.Errorf("invalid data initialization marker")
			}
			restored = true
		case !errors.Is(err, fs.ErrNotExist):
			return err
		}
		if !restored {
			start := time.Now()
			manifest, err := r.store.latest(ctx)
			switch {
			case errors.Is(err, errObjectMissing):
				r.log.Info("no previous snapshot found")
			case err != nil:
				return fmt.Errorf("read latest snapshot: %w", err)
			default:
				err := r.store.restore(ctx, r.data, manifest)
				r.metrics.record("restore", start, transferred(manifest, err))
				if err != nil {
					return err
				}
				restored = true
				r.log.Info("snapshot restored", "key", manifest.Key, "bytes", manifest.Size)
			}
		}
	}
	mount := valueOr(os.Getenv("NEXUS_TEMPLATE_DIR"), templateMount)
	if err := applyTemplates(ctx, r.data, r.store.store, mount, r.cfg.Templates, restored); err != nil {
		return err
	}
	if err := installPlugins(r.data, r.cfg); err != nil {
		return err
	}
	if err := renderPaper(r.data, r.cfg); err != nil {
		return err
	}
	if r.cfg.Snapshot {
		return markInitialized(r.data)
	}
	return nil
}

type backupResult struct {
	manifest snapshotManifest
	err      error
}

func (r *runtime) supervise(ctx context.Context, paper paperProcess, forward <-chan os.Signal) error {
	status := time.NewTicker(annotationInterval)
	defer status.Stop()
	var backupTick <-chan time.Time
	if r.cfg.Snapshot && r.cfg.BackupInterval > 0 {
		ticker := time.NewTicker(r.cfg.BackupInterval)
		defer ticker.Stop()
		backupTick = ticker.C
	}
	backupCtx, cancelBackups := context.WithCancel(ctx)
	defer cancelBackups()
	var backup <-chan backupResult
	var recycle <-chan time.Time
	var recycleTimer *time.Timer
	defer func() {
		if recycleTimer != nil {
			recycleTimer.Stop()
		}
	}()
	for {
		select {
		case <-ctx.Done():
			cancelBackups()
			return r.shutdown(paper, backup, false)
		case <-paper.done():
			cancelBackups()
			r.service.stopping.Store(true)
			r.service.events.heartbeat()
			if backup != nil {
				<-backup
			}
			r.finishResults(context.Background())
			return fmt.Errorf("Paper exited unexpectedly: %w", valueError(paper.err()))
		case request := <-r.service.requests:
			r.log.Info("Paper requested shutdown", "reason", request.reason, "delay", request.delay)
			recycleTimer = time.NewTimer(request.delay)
			recycle = recycleTimer.C
			r.observe(ctx)
		case <-recycle:
			cancelBackups()
			return r.shutdown(paper, backup, true)
		case <-r.service.changed:
			// A first heartbeat or a changed drain flag is handled immediately.
			if !r.service.ready.Load() || r.service.draining() != (r.report.applied[api.AnnotationAgentState] == "draining") {
				r.observe(ctx)
			}
		case <-status.C:
			r.observe(ctx)
		case <-backupTick:
			if backup == nil && r.service.isReady() {
				result := make(chan backupResult, 1)
				backup = result
				go func() {
					var manifest snapshotManifest
					attempt, cancel := context.WithTimeout(backupCtx, 5*time.Minute)
					defer cancel()
					err := backupPaper(attempt, paper, func(saveCtx context.Context) error {
						var saveErr error
						manifest, saveErr = r.saveSnapshot(saveCtx, "backup")
						return saveErr
					})
					if manifest.Key != "" {
						r.prune(backupCtx, manifest.Key)
					}
					result <- backupResult{manifest, err}
				}()
			}
		case result := <-backup:
			backup = nil
			if result.err != nil {
				r.log.Warn("periodic snapshot failed", "error", result.err)
			}
			if result.manifest.Key != "" {
				r.lastBackup = snapshotAnnotation(result.manifest)
				r.observe(ctx)
			}
		case sig, ok := <-forward:
			if !ok {
				forward = nil
			} else if err := paper.signal(sig); err != nil && !errors.Is(err, os.ErrProcessDone) {
				r.log.Debug("could not forward signal to Paper", "signal", sig, "error", err)
			}
		}
	}
}

func (r *runtime) phase() string {
	switch {
	case r.service.draining():
		return "draining"
	case r.service.latest.Load() != nil:
		return "ready"
	default:
		return "starting"
	}
}

func (r *runtime) observe(ctx context.Context) {
	event := r.service.latest.Load()
	if event != nil {
		r.service.ready.Store(true)
	}
	r.report.report(ctx, r.phase(), r.lastBackup, event)
}

func (r *runtime) shutdown(paper paperProcess, backup <-chan backupResult, recycle bool) error {
	r.service.stopping.Store(true)
	r.service.events.heartbeat()
	margin := min(5*time.Second, r.cfg.Grace/5)
	ctx, cancel := context.WithTimeout(context.Background(), r.cfg.Grace-margin)
	defer cancel()
	stopAt, _ := ctx.Deadline()
	if r.cfg.Snapshot {
		stopAt = minTime(stopAt.Add(-min(120*time.Second, r.cfg.Grace/2)), time.Now().Add(90*time.Second))
	}
	jvm, cancelJVM := context.WithDeadline(ctx, stopAt)
	defer cancelJVM()

	var extra map[string]string
	if recycle {
		// Publishing this before the game delay expires lets the operator delete the pod early.
		extra = map[string]string{api.AnnotationShutdownRequested: "true"}
	}
	r.report.report(jvm, "draining", extra, nil)
	if backup != nil {
		select {
		case <-backup:
		case <-jvm.Done():
			killPaper(paper)
			return fmt.Errorf("cancel periodic snapshot: %w", jvm.Err())
		}
	}
	r.report.report(jvm, "stopping", extra, nil)
	if err := stopPaper(jvm, paper, func(err error) {
		r.log.Warn("Paper did not acknowledge save-all flush before stop", "error", err)
	}); err != nil {
		killPaper(paper)
		r.report.report(ctx, "stopped", nil, nil)
		r.finishResults(ctx)
		return fmt.Errorf("Paper did not stop cleanly: %w", err)
	}
	r.service.active.Store(false)
	r.finishResults(ctx)
	if !r.cfg.Snapshot {
		r.report.report(ctx, "stopped", extra, nil)
		return nil
	}
	r.report.report(ctx, "uploading", nil, nil)
	manifest, err := r.saveSnapshot(ctx, "hibernate")
	if err != nil {
		r.report.report(ctx, "stopped", nil, nil)
		return err
	}
	if err := r.reportFinalSnapshot(ctx, manifest); err != nil {
		return err
	}
	r.prune(ctx, manifest.Key)
	return nil
}

func (r *runtime) saveSnapshot(ctx context.Context, operation string) (snapshotManifest, error) {
	start := time.Now()
	manifest, err := r.store.save(ctx, r.data, start)
	r.metrics.record(operation, start, transferred(manifest, err))
	if err == nil {
		r.log.Info("snapshot committed", "operation", operation, "key", manifest.Key, "bytes", manifest.Size)
	}
	return manifest, err
}

func (r *runtime) reportFinalSnapshot(ctx context.Context, manifest snapshotManifest) error {
	request, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	extra := snapshotAnnotation(manifest)
	for {
		err := r.report.update(request, "stopped", extra, time.Now(), nil)
		if err == nil {
			return nil
		}
		timer := time.NewTimer(time.Second)
		select {
		case <-request.Done():
			timer.Stop()
			return fmt.Errorf("snapshot %s committed, but could not notify operator: %w", manifest.Key, err)
		case <-timer.C:
		}
	}
}

func (r *runtime) finishResults(ctx context.Context) {
	drain, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	r.service.events.finish(drain)
}

func (r *runtime) prune(ctx context.Context, key string) {
	request, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := r.store.prune(request, key); err != nil && ctx.Err() == nil {
		r.log.Warn("snapshot retention cleanup failed", "error", err)
	}
}

func snapshotAnnotation(manifest snapshotManifest) map[string]string {
	data, _ := json.Marshal(manifest.ref())
	return map[string]string{api.AnnotationLastSnapshot: string(data)}
}

func transferred(manifest snapshotManifest, err error) int64 {
	if err != nil {
		return 0
	}
	return manifest.Size
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

func valueError(err error) error {
	if err == nil {
		return errors.New("exit status 0 without an agent shutdown request")
	}
	return err
}

func configureSnapshots(ctx context.Context, cfg Config) (snapshots, error) {
	if cfg.Snapshot && (cfg.SnapshotPrefix == "" || cfg.S3Bucket == "") {
		return snapshots{}, fmt.Errorf("snapshot mode requires NEXUS_S3_BUCKET and NEXUS_SERVER_ID or NEXUS_SNAPSHOT_PREFIX")
	}
	needsStore := cfg.Snapshot
	for _, template := range cfg.Templates {
		source, err := url.Parse(template.Source)
		needsStore = needsStore || (err == nil && source.Scheme == "s3")
	}
	s := snapshots{bucket: cfg.S3Bucket, prefix: cfg.SnapshotPrefix, retain: cfg.RetainSnapshots}
	if needsStore {
		store, err := newS3Store(ctx, cfg)
		if err != nil {
			return snapshots{}, err
		}
		s.store = store
	}
	return s, nil
}

func markInitialized(data *os.Root) error {
	return writeDataFile(data, initialized, strings.NewReader("1\n"), 16)
}

func lockData(dir string) (*os.Root, func(), error) {
	if err := os.MkdirAll(dir, 0750); err != nil {
		return nil, nil, err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, nil, err
	}
	file, err := root.OpenFile(internalPrefix+"lock", os.O_CREATE|os.O_RDWR|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0600)
	if err != nil {
		root.Close()
		return nil, nil, err
	}
	closeData := func() {
		file.Close()
		root.Close()
	}
	if err := unix.Flock(int(file.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		closeData()
		return nil, nil, fmt.Errorf("lock %s (data directory already in use): %w", dir, err)
	}
	entries, err := fs.ReadDir(root.FS(), ".")
	if err != nil {
		closeData()
		return nil, nil, err
	}
	for _, entry := range entries {
		if name := entry.Name(); strings.HasPrefix(name, internalPrefix+"stage-") || strings.HasPrefix(name, internalPrefix+"write-") {
			if err := root.RemoveAll(name); err != nil {
				closeData()
				return nil, nil, err
			}
		}
	}
	return root, closeData, nil
}
