package agent

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func snapshotRelay(q *quiesce) *http.ServeMux {
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+quiescePath, q.serve)
	mux.HandleFunc("POST "+quiescePath+"/{id}/{phase}", q.serve)
	mux.HandleFunc("POST "+quiescePath+"/{id}/prepared", q.waitCapture)
	return mux
}

func quiesceRequest(ctx context.Context, handler http.Handler, method, path string) *httptest.ResponseRecorder {
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, httptest.NewRequest(method, path, nil).WithContext(ctx))
	return response
}

func waitLease(t *testing.T, handler http.Handler) string {
	t.Helper()
	for end := time.Now().Add(time.Second); time.Now().Before(end); {
		response := quiesceRequest(t.Context(), handler, http.MethodGet, quiescePath)
		if response.Code == http.StatusOK {
			return quiescePath + "/" + response.Body.String()
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatal("Paper did not receive a snapshot lease")
	return ""
}

func TestSnapshotQuiesceFailures(t *testing.T) {
	for _, test := range []struct {
		name, want   string
		action       func(*testing.T, http.Handler, string, <-chan struct{}, context.CancelFunc)
		neverCapture bool
	}{
		{"plugin timeout", "Paper aborted snapshot", func(t *testing.T, h http.Handler, lease string, _ <-chan struct{}, _ context.CancelFunc) {
			if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/aborted").Code; status != 204 {
				t.Fatalf("abort status = %d", status)
			}
		}, true},
		{"Paper unresponsive", "deadline exceeded", func(*testing.T, http.Handler, string, <-chan struct{}, context.CancelFunc) {}, true},
		{"Paper crashed during capture", "Paper disconnected", func(t *testing.T, h http.Handler, lease string, started <-chan struct{}, _ context.CancelFunc) {
			request, cancel := context.WithCancel(t.Context())
			defer cancel()
			go quiesceRequest(request, h, http.MethodPost, lease+"/prepared")
			waitCaptureStart(t, started)
			cancel()
		}, false},
		{"stop during capture", "context canceled", func(t *testing.T, h http.Handler, lease string, started <-chan struct{}, stop context.CancelFunc) {
			go quiesceRequest(t.Context(), h, http.MethodPost, lease+"/prepared")
			waitCaptureStart(t, started)
			stop()
		}, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			q := &quiesce{}
			h := snapshotRelay(q)
			ctx, stop := context.WithCancel(t.Context())
			defer stop()
			result := make(chan error, 1)
			started := make(chan struct{})
			go func() {
				result <- q.capture(ctx, quiesceLimits{100 * time.Millisecond, time.Second, time.Second}, func(ctx context.Context) error {
					close(started)
					<-ctx.Done()
					return context.Cause(ctx)
				})
			}()
			lease := waitLease(t, h)
			test.action(t, h, lease, started, stop)
			if err := <-result; err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("capture error = %v, want %s", err, test.want)
			}
			if test.neverCapture && signaled(started) {
				t.Fatal("capture started without a preparation acknowledgment")
			}
			if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/released").Code; status != 409 {
				t.Fatalf("stale release status = %d", status)
			}
			// A fresh attempt can recover once Paper responds again.
			go func() {
				result <- q.capture(t.Context(), quiesceLimits{time.Second, time.Second, time.Second}, func(context.Context) error { return nil })
			}()
			releaseSnapshot(t, h, waitLease(t, h))
			if err := <-result; err != nil {
				t.Fatalf("fresh capture failed: %v", err)
			}
		})
	}
}

func waitCaptureStart(t *testing.T, started <-chan struct{}) {
	t.Helper()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("the snapshot fixture never entered capture")
	}
}

func releaseSnapshot(t *testing.T, h http.Handler, lease string) {
	t.Helper()
	if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/prepared").Code; status != 204 {
		t.Fatalf("capture status = %d", status)
	}
	if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/released").Code; status != 204 {
		t.Fatalf("release status = %d", status)
	}
}

func TestOnlineSnapshotPublishesOnlyAfterPaperRelease(t *testing.T) {
	for _, release := range []bool{true, false} {
		t.Run(fmt.Sprintf("release=%t", release), func(t *testing.T) {
			root, err := os.OpenRoot(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			defer root.Close()
			if err := root.WriteFile("ledger", []byte("before"), 0600); err != nil {
				t.Fatal(err)
			}
			q := &quiesce{}
			h := snapshotRelay(q)
			storage := &memoryStore{files: make(map[string][]byte)}
			store := snapshots{store: storage, bucket: "bucket", prefix: "server"}
			type response struct {
				manifest snapshotManifest
				err      error
			}
			result := make(chan response, 1)
			go func() {
				manifest, err := store.saveOnline(t.Context(), root, q, time.Now(), receipt{Kind: "periodic"})
				result <- response{manifest, err}
			}()
			lease := waitLease(t, h)
			if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/prepared").Code; status != 204 {
				t.Fatalf("capture status = %d", status)
			}
			if len(storage.files) != 0 {
				t.Fatal("snapshot was published while Paper was quiesced")
			}
			if err := root.WriteFile("ledger", []byte("after"), 0600); err != nil {
				t.Fatal(err)
			}
			phase := "released"
			if !release {
				phase = "aborted"
			}
			if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/"+phase).Code; status != 204 {
				t.Fatalf("%s status = %d", phase, status)
			}
			got := <-result
			if !release {
				if got.err == nil || len(storage.files) != 0 {
					t.Fatalf("aborted capture committed: %+v", got)
				}
				return
			}
			if got.err != nil || got.manifest.Kind != "periodic" {
				t.Fatalf("capture failed: %+v", got)
			}
			if err := store.restore(t.Context(), root, got.manifest); err != nil {
				t.Fatal(err)
			}
			file, err := root.Open("ledger")
			if err != nil {
				t.Fatal(err)
			}
			defer file.Close()
			if body, err := io.ReadAll(file); err != nil || string(body) != "before" {
				t.Fatalf("restored %q, %v", body, err)
			}
		})
	}
}

func TestConcurrentSnapshotRejected(t *testing.T) {
	q := &quiesce{}
	h := snapshotRelay(q)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	result := make(chan error, 1)
	capture := func(context.Context) error { return nil }
	go func() {
		result <- q.capture(ctx, quiesceLimits{time.Second, time.Second, time.Second}, capture)
	}()
	lease := waitLease(t, h)
	if err := q.capture(t.Context(), quiesceLimits{}, capture); err == nil {
		t.Fatal("overlapping lease was accepted")
	}
	cancel()
	if err := <-result; !errors.Is(err, context.Canceled) {
		t.Fatalf("cancel = %v", err)
	}
	if status := quiesceRequest(t.Context(), h, http.MethodPost, lease+"/prepared").Code; status != 409 {
		t.Fatalf("late prepare status = %d", status)
	}
}
