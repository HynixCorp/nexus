package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sync"
	"time"

	"github.com/google/uuid"
)

const quiescePath = "/nexus-local/snapshot"

// quiesce brokers a single online snapshot on the Paper-only loopback listener.
// A successful capture needs both a preparation acknowledgement and proof that
// Paper received the capture result before its local watchdog released saving.
type quiesce struct {
	mu      sync.Mutex
	current *snapshotLease
}

type snapshotLease struct {
	id                        string
	ready, captured, released chan struct{}
	ctx                       context.Context
	cancel                    context.CancelCauseFunc
}

func (q *quiesce) serve(w http.ResponseWriter, req *http.Request) {
	q.mu.Lock()
	defer q.mu.Unlock()
	lease := q.current
	if req.Method == http.MethodGet {
		if lease == nil || lease.ctx.Err() != nil || signaled(lease.ready) {
			w.WriteHeader(http.StatusNoContent)
		} else {
			fmt.Fprint(w, lease.id)
		}
		return
	}
	if lease == nil || lease.id != req.PathValue("id") || lease.ctx.Err() != nil {
		http.Error(w, "snapshot lease is no longer active", http.StatusConflict)
		return
	}
	switch req.PathValue("phase") {
	case "released":
		select {
		case <-lease.captured:
			closeOnce(lease.released)
		default:
			http.Error(w, "snapshot capture has not completed", http.StatusConflict)
			return
		}
	case "aborted":
		lease.cancel(errors.New("Paper aborted snapshot preparation or release"))
	default:
		http.NotFound(w, req)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (q *quiesce) waitCapture(w http.ResponseWriter, req *http.Request) {
	q.mu.Lock()
	lease := q.current
	if lease == nil || req.PathValue("id") != lease.id || lease.ctx.Err() != nil {
		q.mu.Unlock()
		http.Error(w, "snapshot lease is no longer active", http.StatusConflict)
		return
	}
	closeOnce(lease.ready)
	q.mu.Unlock()
	select {
	case <-lease.captured:
		if lease.ctx.Err() == nil {
			w.WriteHeader(http.StatusNoContent)
			return
		}
	case <-lease.ctx.Done():
	case <-req.Context().Done():
		lease.cancel(errors.New("Paper disconnected before capture completed"))
	}
	http.Error(w, "snapshot capture canceled", http.StatusConflict)
}

func closeOnce(ch chan struct{}) {
	if !signaled(ch) {
		close(ch)
	}
}

func signaled(ch <-chan struct{}) bool {
	select {
	case <-ch:
		return true
	default:
		return false
	}
}

type quiesceLimits struct {
	prepare, capture, release time.Duration
}

var onlineSnapshotLimits = quiesceLimits{30 * time.Second, 12 * time.Second, 3 * time.Second}

// capture holds a lease only while staging the archive locally. A canceled
// attempt never supplies a publishable archive, even if the capture finished.
func (q *quiesce) capture(ctx context.Context, limits quiesceLimits, capture func(context.Context) error) error {
	ctx, cancel := context.WithCancelCause(ctx)
	lease := &snapshotLease{id: uuid.NewString(), ctx: ctx, cancel: cancel,
		ready: make(chan struct{}), captured: make(chan struct{}), released: make(chan struct{})}
	q.mu.Lock()
	if q.current != nil {
		q.mu.Unlock()
		cancel(nil)
		return errors.New("another snapshot lease is active")
	}
	q.current = lease
	q.mu.Unlock()
	defer func() {
		cancel(nil)
		q.mu.Lock()
		q.current = nil
		q.mu.Unlock()
	}()

	if err := waitSnapshotPhase(ctx, limits.prepare, lease.ready); err != nil {
		return fmt.Errorf("wait for Paper snapshot preparation: %w", err)
	}
	readCtx, stop := context.WithTimeout(ctx, limits.capture)
	err := capture(readCtx)
	if err == nil {
		err = readCtx.Err()
	}
	stop()
	if err != nil {
		return fmt.Errorf("capture quiesced data: %w", err)
	}
	close(lease.captured)
	if err := waitSnapshotPhase(ctx, limits.release, lease.released); err != nil {
		return fmt.Errorf("wait for Paper snapshot release: %w", err)
	}
	return context.Cause(ctx)
}

func waitSnapshotPhase(ctx context.Context, limit time.Duration, signal <-chan struct{}) error {
	phase, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	select {
	case <-signal:
		return context.Cause(phase)
	case <-phase.Done():
		return context.Cause(phase)
	}
}

func (s snapshots) saveOnline(ctx context.Context, data *os.Root, q *quiesce, now time.Time, proof receipt) (snapshotManifest, error) {
	archive, err := os.CreateTemp(data.Name(), internalPrefix+"write-online-")
	if err != nil {
		return snapshotManifest{}, err
	}
	defer os.Remove(archive.Name())
	defer archive.Close()
	hash := sha256.New()
	counter := boundedWriter{Writer: io.MultiWriter(archive, hash)}
	if err := q.capture(ctx, onlineSnapshotLimits, func(ctx context.Context) error {
		return archiveData(ctx, data, &counter)
	}); err != nil {
		return snapshotManifest{}, err
	}
	if _, err := archive.Seek(0, io.SeekStart); err != nil {
		return snapshotManifest{}, err
	}
	manifest := s.newManifest(now, proof, "")
	manifest.Size, manifest.SHA256 = counter.size, hex.EncodeToString(hash.Sum(nil))
	if err := s.store.upload(ctx, s.bucket, manifest.Key, archive); err != nil {
		return snapshotManifest{}, fmt.Errorf("upload snapshot: %w", err)
	}
	if err := ctx.Err(); err != nil {
		return snapshotManifest{}, err
	}
	return s.commitArchive(ctx, manifest)
}
