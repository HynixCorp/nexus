package agent

import (
	"encoding/json"
	"testing"
	"time"

	"github.com/google/uuid"
)

func TestOnlinePrunePreservesPinnedHostingActivation(t *testing.T) {
	ctx := t.Context()
	store, storage := testStore(1)
	store.recordHistory = true
	root := testRoot(t)
	testWrite(t, root, "world/region/example", "world bytes")
	now := time.Now()
	activated, err := store.saveWithActivation(ctx, root, now, receipt{Kind: "periodic"}, "originating-job")
	if err != nil {
		t.Fatal(err)
	}
	pin, err := json.Marshal(activated)
	if err != nil {
		t.Fatal(err)
	}
	if err := storage.put(ctx, store.bucket, store.prefix+"/points/"+uuid.NewString()+".json", pin); err != nil {
		t.Fatal(err)
	}
	expired, err := store.save(ctx, root, now.Add(time.Second))
	if err != nil {
		t.Fatal(err)
	}
	q := &quiesce{}
	relay := snapshotRelay(q)
	result := make(chan backupResult, 1)
	go func() {
		manifest, err := store.saveOnline(ctx, root, q, now.Add(2*time.Second), receipt{Kind: "periodic"})
		result <- backupResult{manifest, err}
	}()
	releaseSnapshot(t, relay, waitLease(t, relay))
	online := <-result
	if online.err != nil {
		t.Fatal(online.err)
	}
	if err := store.prune(ctx, online.manifest.Key); err != nil {
		t.Fatal(err)
	}
	for _, archive := range []string{activated.Key, online.manifest.Key} {
		for _, key := range []string{archive, archive + ".json"} {
			if _, exists := storage.files[store.bucket+"/"+key]; !exists {
				t.Errorf("prune removed %s", key)
			}
		}
	}
	if _, exists := storage.files[store.bucket+"/"+expired.Key]; exists {
		t.Errorf("prune left expired archive %s", expired.Key)
	}
	var metadata snapshotManifest
	if err := json.Unmarshal(storage.files[store.bucket+"/"+activated.Key+".json"], &metadata); err != nil {
		t.Fatal(err)
	}
	if metadata.HostingOperation != "originating-job" {
		t.Fatalf("hosting operation = %q", metadata.HostingOperation)
	}
}
