package agent

import (
	"encoding/xml"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/credentials"
)

// versionedBucket is a small S3 double that keeps object versions and delete markers.
type versionedBucket struct {
	mu sync.Mutex
	// versions is ordered by key, newest version first.
	versions []bucketVersion
	next     int
	deleted  []string
	pageSize int
	// listVersions is the status of the version listing: 200, 403 or 501.
	listVersions int
	// denyVersionDelete rejects deletes that name a version.
	denyVersionDelete bool
	// loosePrefix returns keys outside the requested prefix, as some stores do.
	loosePrefix bool
}

type bucketVersion struct {
	key, id string
	size    int64
	marker  bool
}

func newVersionedBucket() *versionedBucket {
	return &versionedBucket{pageSize: 1000, listVersions: http.StatusOK}
}

// put stores a new current version of the key.
func (b *versionedBucket) put(key string, size int64) {
	b.insert(bucketVersion{key: key, size: size})
}

func (b *versionedBucket) insert(version bucketVersion) {
	b.next++
	version.id = "v" + strconv.Itoa(b.next)
	index := slices.IndexFunc(b.versions, func(existing bucketVersion) bool { return existing.key >= version.key })
	if index < 0 {
		index = len(b.versions)
	}
	b.versions = slices.Insert(b.versions, index, version)
}

// bytes is what the provider bills: every stored version, current or not.
func (b *versionedBucket) bytes(prefix string) (total int64) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, version := range b.versions {
		if strings.HasPrefix(version.key, prefix) {
			total += version.size
		}
	}
	return total
}

func (b *versionedBucket) count(prefix string) (count int) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, version := range b.versions {
		if strings.HasPrefix(version.key, prefix) {
			count++
		}
	}
	return count
}

func (b *versionedBucket) has(key string) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return slices.ContainsFunc(b.versions, func(version bucketVersion) bool { return version.key == key })
}

func (b *versionedBucket) latest(index int) bool {
	return index == 0 || b.versions[index-1].key != b.versions[index].key
}

func (b *versionedBucket) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	b.mu.Lock()
	defer b.mu.Unlock()
	bucket, key, _ := strings.Cut(strings.TrimPrefix(r.URL.Path, "/"), "/")
	query := r.URL.Query()
	fail := func(status int, code string) {
		w.Header().Set("Content-Type", "application/xml")
		w.WriteHeader(status)
		fmt.Fprintf(w, "<Error><Code>%s</Code><Message>%s</Message></Error>", code, code)
	}
	switch {
	case bucket != "worlds":
		fail(http.StatusNotFound, "NoSuchBucket")
	case r.Method == http.MethodDelete:
		id := query.Get("versionId")
		if id == "" {
			// A plain delete hides the object behind a delete marker.
			b.deleted = append(b.deleted, key)
			b.insert(bucketVersion{key: key, marker: true})
		} else if b.denyVersionDelete {
			fail(http.StatusForbidden, "AccessDenied")
			return
		} else {
			b.deleted = append(b.deleted, key+"@"+id)
			b.versions = slices.DeleteFunc(b.versions, func(version bucketVersion) bool {
				return version.key == key && version.id == id
			})
		}
		w.WriteHeader(http.StatusNoContent)
	case r.Method == http.MethodGet && query.Has("versions"):
		if b.listVersions != http.StatusOK {
			fail(b.listVersions, map[int]string{http.StatusForbidden: "AccessDenied", http.StatusNotImplemented: "NotImplemented"}[b.listVersions])
			return
		}
		b.listPage(w, query.Get("prefix"), query.Get("key-marker"), query.Get("version-id-marker"), query.Get("max-keys"))
	case r.Method == http.MethodGet && query.Get("list-type") == "2":
		type content struct {
			Key  string
			Size int64
		}
		var result struct {
			XMLName  xml.Name `xml:"ListBucketResult"`
			Contents []content
		}
		for index, version := range b.versions {
			if b.latest(index) && !version.marker && strings.HasPrefix(version.key, query.Get("prefix")) {
				result.Contents = append(result.Contents, content{version.key, version.size})
			}
		}
		w.Header().Set("Content-Type", "application/xml")
		_ = xml.NewEncoder(w).Encode(result)
	default:
		fail(http.StatusNotImplemented, "NotImplemented")
	}
}

func (b *versionedBucket) listPage(w http.ResponseWriter, prefix, keyMarker, versionMarker, maxKeys string) {
	type entry struct {
		Key, VersionId string
		IsLatest       bool
		LastModified   string
		Size           int64 `xml:",omitempty"`
	}
	var result struct {
		XMLName             xml.Name `xml:"ListVersionsResult"`
		IsTruncated         bool
		NextKeyMarker       string  `xml:",omitempty"`
		NextVersionIdMarker string  `xml:",omitempty"`
		Version             []entry `xml:"Version"`
		DeleteMarker        []entry `xml:"DeleteMarker"`
	}
	limit := b.pageSize
	if requested, err := strconv.Atoi(maxKeys); err == nil && requested < limit {
		limit = requested
	}
	started := keyMarker == ""
	returned := 0
	for index, version := range b.versions {
		if !started {
			started = version.key == keyMarker && version.id == versionMarker
			continue
		}
		if !b.loosePrefix && !strings.HasPrefix(version.key, prefix) {
			continue
		}
		if returned == limit {
			result.IsTruncated = true
			break
		}
		item := entry{Key: version.key, VersionId: version.id, IsLatest: b.latest(index), LastModified: time.Unix(0, 0).UTC().Format(time.RFC3339), Size: version.size}
		if version.marker {
			result.DeleteMarker = append(result.DeleteMarker, item)
		} else {
			result.Version = append(result.Version, item)
		}
		result.NextKeyMarker, result.NextVersionIdMarker = version.key, version.id
		returned++
	}
	if !result.IsTruncated {
		result.NextKeyMarker, result.NextVersionIdMarker = "", ""
	}
	w.Header().Set("Content-Type", "application/xml")
	_ = xml.NewEncoder(w).Encode(result)
}

func testS3(t *testing.T, bucket *versionedBucket) (*s3Store, string) {
	t.Helper()
	server := httptest.NewServer(bucket)
	t.Cleanup(server.Close)
	store, err := newS3Store(t.Context(), Config{S3Endpoint: server.URL, S3Region: "us-east-1"},
		awsconfig.WithCredentialsProvider(credentials.NewStaticCredentialsProvider("key", "secret", "")),
		awsconfig.WithRetryMaxAttempts(1))
	if err != nil {
		t.Fatal(err)
	}
	return store, server.URL
}

func snapshotKey(day int) string {
	return fmt.Sprintf("servers/srv-a/snapshots/2026-11-%02dT00:00:00Z.tar.zst", day)
}

func TestRetentionDeletesEveryVersionOnVersionedBuckets(t *testing.T) {
	t.Parallel()
	bucket := newVersionedBucket()
	for day := 1; day <= 7; day++ {
		bucket.put(snapshotKey(day), 100)
	}
	// An archive that an earlier agent version already "deleted": hidden, still billed.
	bucket.put(snapshotKey(1), 100)
	bucket.insert(bucketVersion{key: snapshotKey(1), marker: true})
	bucket.put("servers/srv-a/snapshots/2026-11-01T00:00:00Z.tar.zst.partial", 5)
	bucket.put("servers/srv-b/snapshots/2026-11-01T00:00:00Z.tar.zst", 100)
	store, _ := testS3(t, bucket)
	before := bucket.bytes("servers/srv-a/")

	// The listing hides the delete-marked archive, so it is removed directly as well.
	if err := store.delete(t.Context(), "worlds", snapshotKey(1)); err != nil {
		t.Fatal(err)
	}
	if err := (snapshots{store: store, bucket: "worlds", prefix: "servers/srv-a", retain: 3}).prune(t.Context(), snapshotKey(7)); err != nil {
		t.Fatal(err)
	}
	after := bucket.bytes("servers/srv-a/")
	if want := int64(3*100 + 5); after != want || after >= before {
		t.Fatalf("retention left %d billable bytes of %d, want %d", after, before, want)
	}
	for day := 1; day <= 7; day++ {
		if kept := bucket.has(snapshotKey(day)); kept != (day >= 5) {
			t.Fatalf("archive for day %d kept = %v", day, kept)
		}
	}
	if bucket.bytes("servers/srv-b/") != 100 {
		t.Fatal("retention touched another world")
	}
	for _, deleted := range bucket.deleted {
		if !strings.Contains(deleted, "@") {
			t.Fatalf("delete of %s named no version and would only add a delete marker", deleted)
		}
	}
	// The current version goes last, so an interrupted delete stays visible to the next run.
	var order []string
	for _, deleted := range bucket.deleted {
		if strings.HasPrefix(deleted, snapshotKey(1)+"@") {
			order = append(order, deleted)
		}
	}
	if len(order) != 3 || !strings.HasSuffix(order[2], "@v9") {
		t.Fatalf("versions of the hidden archive were deleted as %v", order)
	}
}

func TestDeleteFallsBackWithoutVersionSupportOrPermission(t *testing.T) {
	t.Parallel()
	for name, configure := range map[string]func(*versionedBucket){
		"store without versions":     func(b *versionedBucket) { b.listVersions = http.StatusNotImplemented },
		"writer cannot list":         func(b *versionedBucket) { b.listVersions = http.StatusForbidden },
		"writer cannot delete by ID": func(b *versionedBucket) { b.denyVersionDelete = true },
	} {
		t.Run(name, func(t *testing.T) {
			bucket := newVersionedBucket()
			bucket.put(snapshotKey(1), 100)
			configure(bucket)
			store, _ := testS3(t, bucket)
			if err := store.delete(t.Context(), "worlds", snapshotKey(1)); err != nil {
				t.Fatal(err)
			}
			if !slices.Equal(bucket.deleted, []string{snapshotKey(1)}) {
				t.Fatalf("fallback deletes = %v", bucket.deleted)
			}
			keys, err := store.list(t.Context(), "worlds", "servers/srv-a/")
			if err != nil || len(keys) != 0 {
				t.Fatalf("object is still listed: %v, %v", keys, err)
			}
		})
	}
}

func TestSnapshotPurgerRemovesAWorldCompletely(t *testing.T) {
	t.Parallel()
	bucket := newVersionedBucket()
	bucket.pageSize = 2
	for day := 1; day <= 4; day++ {
		bucket.put(snapshotKey(day), 100)
	}
	for range 3 {
		bucket.put("servers/srv-a/latest.json", 1)
	}
	bucket.insert(bucketVersion{key: snapshotKey(2), marker: true})
	bucket.put("servers/srv-ab/latest.json", 1)
	bucket.put("servers/srv-b/latest.json", 1)
	bucket.put("templates/survival.zip", 9)
	_, endpoint := testS3(t, bucket)
	purge, err := SnapshotPurger(t.Context(), endpoint, "us-east-1", credentials.NewStaticCredentialsProvider("key", "secret", ""))
	if err != nil {
		t.Fatal(err)
	}
	for _, prefix := range []string{"", "servers/", "servers/srv-a", "servers//", "servers/srv-a/snapshots/", "templates/", "/"} {
		if err := purge(t.Context(), "worlds", prefix); err == nil {
			t.Fatalf("prefix %q was accepted", prefix)
		}
	}
	if err := purge(t.Context(), "", "servers/srv-a/"); err == nil {
		t.Fatal("an empty bucket was accepted")
	}
	if len(bucket.deleted) != 0 {
		t.Fatalf("rejected requests deleted %v", bucket.deleted)
	}
	if err := purge(t.Context(), "worlds", "servers/srv-a/"); err != nil {
		t.Fatal(err)
	}
	if bucket.count("servers/srv-a/") != 0 {
		t.Fatalf("%d versions remain", bucket.count("servers/srv-a/"))
	}
	if bucket.count("") != 3 {
		t.Fatalf("purge removed objects outside the world: %d remain", bucket.count(""))
	}
	// A repeated purge of an already empty prefix succeeds.
	if err := purge(t.Context(), "worlds", "servers/srv-a/"); err != nil {
		t.Fatal(err)
	}
}

func TestSnapshotPurgerReportsWhatItCannotConfirm(t *testing.T) {
	t.Parallel()
	t.Run("version listing denied", func(t *testing.T) {
		bucket := newVersionedBucket()
		bucket.put(snapshotKey(1), 100)
		bucket.listVersions = http.StatusForbidden
		_, endpoint := testS3(t, bucket)
		purge, err := SnapshotPurger(t.Context(), endpoint, "us-east-1", credentials.NewStaticCredentialsProvider("key", "secret", ""))
		if err != nil {
			t.Fatal(err)
		}
		// Plain deletes would leave billable hidden versions, so the purge is not reported as done.
		if err := purge(t.Context(), "worlds", "servers/srv-a/"); err == nil || len(bucket.deleted) != 0 {
			t.Fatalf("purge without version access returned %v after deleting %v", err, bucket.deleted)
		}
	})
	t.Run("store without versions", func(t *testing.T) {
		bucket := newVersionedBucket()
		bucket.put(snapshotKey(1), 100)
		bucket.put("servers/srv-b/latest.json", 1)
		bucket.listVersions = http.StatusNotImplemented
		store, _ := testS3(t, bucket)
		if err := store.purge(t.Context(), "worlds", "servers/srv-a/", false); err != nil {
			t.Fatal(err)
		}
		if !slices.Equal(bucket.deleted, []string{snapshotKey(1)}) {
			t.Fatalf("deleted %v", bucket.deleted)
		}
	})
	t.Run("loose prefix match", func(t *testing.T) {
		bucket := newVersionedBucket()
		bucket.put(snapshotKey(1), 100)
		bucket.put("servers/srv-b/latest.json", 1)
		bucket.loosePrefix = true
		store, _ := testS3(t, bucket)
		if err := store.purge(t.Context(), "worlds", "servers/srv-a/", false); err != nil {
			t.Fatal(err)
		}
		if bucket.count("servers/srv-b/") != 1 {
			t.Fatal("purge followed a listing outside its prefix")
		}
	})
}
