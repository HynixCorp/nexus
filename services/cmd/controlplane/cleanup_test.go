package main

import (
	"testing"

	cp "github.com/InfinityZ25/nexus/services/internal/controlplane"
)

func TestSnapshotCleanupConfiguration(t *testing.T) {
	for _, name := range []string{
		"NEXUS_S3_ENDPOINT", "NEXUS_S3_REGION", "NEXUS_S3_BUCKET", "NEXUS_SNAPSHOT_ISSUER",
		"NEXUS_SNAPSHOT_CLEANUP_ACCESS_KEY_ID", "NEXUS_SNAPSHOT_CLEANUP_SECRET_ACCESS_KEY",
	} {
		t.Setenv(name, "")
	}
	// Without a bucket, deletions stay queued and no world is assigned a store.
	if target, purge := snapshotCleanup(nil); purge != nil || target.Bucket != "" {
		t.Fatalf("cleanup enabled without a bucket: %+v", target)
	}
	t.Setenv("NEXUS_S3_ENDPOINT", "http://minio:9000")
	t.Setenv("NEXUS_S3_BUCKET", "worlds")
	target, purge := snapshotCleanup(nil)
	if want := (cp.SnapshotTarget{Endpoint: "http://minio:9000", Region: "us-east-1", Bucket: "worlds"}); target != want || purge == nil {
		t.Fatalf("target = %+v, purge configured = %v", target, purge != nil)
	}
	// The purge only ever accepts one world's prefix, whatever store it addresses.
	for _, prefix := range []string{"", "servers/", "templates/", "servers/srv-a/snapshots/"} {
		if err := purge(t.Context(), target, prefix); err == nil {
			t.Fatalf("prefix %q was accepted", prefix)
		}
	}
	if err := purge(t.Context(), cp.SnapshotTarget{Endpoint: "not a url"}, "servers/srv-a/"); err == nil {
		t.Fatal("an invalid endpoint was accepted")
	}
}
