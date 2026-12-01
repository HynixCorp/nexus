package controlplane

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

type b2Key struct {
	Name    string   `json:"keyName"`
	ID      string   `json:"applicationKeyId"`
	Buckets []string `json:"bucketIds"`
}

// fakeB2 serves the native key API over a mutable key table, one key per list page.
type fakeB2 struct {
	t       *testing.T
	mu      sync.Mutex
	keys    []b2Key
	created int
	server  *httptest.Server
}

func newFakeB2(t *testing.T, keys ...b2Key) *fakeB2 {
	fake := &fakeB2{t: t, keys: keys}
	fake.server = httptest.NewTLSServer(http.HandlerFunc(fake.serve))
	t.Cleanup(fake.server.Close)
	return fake
}

func (f *fakeB2) issuer(bucketID string) *B2SnapshotIssuer {
	issuer, err := NewB2SnapshotIssuer(bucketID, SnapshotCredentials{"admin-key", "admin-secret"})
	must(f.t, err)
	issuer.http = f.server.Client()
	issuer.authURL = f.server.URL + b2APIPath + "b2_authorize_account"
	return issuer
}

func (f *fakeB2) ids() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	ids := make([]string, len(f.keys))
	for i, key := range f.keys {
		ids[i] = key.ID
	}
	slices.Sort(ids)
	return ids
}

func (f *fakeB2) serve(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	write := func(value any) { _ = json.NewEncoder(w).Encode(value) }
	operation := strings.TrimPrefix(r.URL.Path, b2APIPath)
	if operation == "b2_authorize_account" {
		id, key, ok := r.BasicAuth()
		if r.Method != http.MethodGet || !ok || id != "admin-key" || key != "admin-secret" {
			f.t.Error("incorrect B2 Basic authorization")
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		write(map[string]any{
			"accountId": "test-account", "authorizationToken": "test-token",
			"apiInfo": map[string]any{"storageApi": map[string]string{"apiUrl": f.server.URL}},
		})
		return
	}
	if r.Method != http.MethodPost || r.Header.Get("Authorization") != "test-token" {
		f.t.Error("incorrect native API request")
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	switch operation {
	case "b2_list_keys":
		var req struct {
			Account string `json:"accountId"`
			Cursor  string `json:"startApplicationKeyId"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Account != "test-account" {
			f.t.Error("incorrect list request")
		}
		start := 0
		if req.Cursor != "" {
			start = slices.IndexFunc(f.keys, func(key b2Key) bool { return key.ID == req.Cursor })
		}
		page := map[string]any{"keys": []b2Key{}}
		if start >= 0 && start < len(f.keys) {
			page["keys"] = f.keys[start : start+1]
			if start+1 < len(f.keys) {
				page["nextApplicationKeyId"] = f.keys[start+1].ID
			}
		}
		write(page)
	case "b2_create_key":
		var req struct {
			Account      string   `json:"accountId"`
			KeyName      string   `json:"keyName"`
			Prefix       string   `json:"namePrefix"`
			Buckets      []string `json:"bucketIds"`
			Capabilities []string `json:"capabilities"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Account != "test-account" ||
			req.Prefix != "servers/world/" || len(req.Buckets) != 1 ||
			!slices.Equal(req.Capabilities, []string{"listFiles", "readFiles", "writeFiles", "deleteFiles"}) {
			f.t.Errorf("unexpected key scope: %#v", req)
		}
		f.created++
		id := "writer-" + req.Buckets[0]
		f.keys = append(f.keys, b2Key{Name: req.KeyName, ID: id, Buckets: req.Buckets})
		write(map[string]string{"applicationKeyId": id, "applicationKey": "writer-secret"})
	case "b2_delete_key":
		var req map[string]string
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			f.t.Error("incorrect delete request")
		}
		before := len(f.keys)
		f.keys = slices.DeleteFunc(f.keys, func(key b2Key) bool { return key.ID == req["applicationKeyId"] })
		if len(f.keys) == before {
			w.WriteHeader(http.StatusBadRequest)
			write(map[string]string{"code": "bad_application_key_id"})
			return
		}
		write(map[string]string{"applicationKeyId": req["applicationKeyId"]})
	default:
		http.NotFound(w, r)
	}
}

func TestB2IssuesAndRevokesOnlyScopedKeys(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	name := snapshotUser(cr)
	b2 := newFakeB2(t,
		b2Key{name, "foreign-bucket", []string{"other-bucket"}},
		b2Key{name, "interrupted-issue", []string{"snapshot-bucket"}},
		b2Key{"unrelated", "other-world", []string{"snapshot-bucket"}},
	)
	issuer := b2.issuer("snapshot-bucket")

	credentials, err := issuer.Issue(t.Context(), cr)
	must(t, err)
	if credentials != (SnapshotCredentials{"writer-snapshot-bucket", "writer-secret"}) {
		t.Fatal("unexpected issued credentials")
	}
	if got := b2.ids(); !slices.Equal(got, []string{"foreign-bucket", "other-world", "writer-snapshot-bucket"}) {
		t.Fatalf("issuing must replace only this world's key in this bucket: %v", got)
	}
	// Credentials from before the issued identity was recorded revoke by the configured bucket.
	must(t, issuer.Revoke(t.Context(), cr, issuedSnapshot{}))
	if got := b2.ids(); !slices.Equal(got, []string{"foreign-bucket", "other-world"}) {
		t.Fatalf("revocation deleted %v", got)
	}
	cr.Spec.Persistence.SnapshotPrefix = "servers/other/"
	if _, err := issuer.Issue(t.Context(), cr); err == nil {
		t.Fatal("B2 issuer accepted a custom prefix")
	}
}

func TestB2RevokesIssuedKeyAfterBucketChange(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	name := snapshotUser(cr)
	b2 := newFakeB2(t,
		b2Key{name, "foreign-bucket", []string{"unrelated-bucket"}},
		b2Key{"unrelated", "other-world", []string{"old-bucket"}},
	)
	issued, err := b2.issuer("old-bucket").Issue(t.Context(), cr)
	must(t, err)
	record := issuedSnapshot{Storage: "old-bucket", KeyID: issued.AccessKeyID}
	// A key left behind by an interrupted issuance in the original bucket has no recorded ID.
	b2.keys = append(b2.keys, b2Key{name, "interrupted-issue", []string{"old-bucket"}})

	// The deployment now issues into another bucket.
	moved := b2.issuer("new-bucket")
	// A record naming another world's key must not delete it.
	must(t, moved.Revoke(t.Context(), cr, issuedSnapshot{Storage: "new-bucket", KeyID: "other-world"}))
	if got := b2.ids(); !slices.Equal(got, []string{"foreign-bucket", "interrupted-issue", "other-world", "writer-old-bucket"}) {
		t.Fatalf("a mismatched record deleted keys: %v", got)
	}
	must(t, moved.Revoke(t.Context(), cr, record))
	if got := b2.ids(); !slices.Equal(got, []string{"foreign-bucket", "other-world"}) {
		t.Fatalf("keys issued for the original bucket survived: %v", got)
	}
	// Revocation is retried until the finalizer is removed.
	must(t, moved.Revoke(t.Context(), cr, record))
	if b2.created != 1 {
		t.Fatalf("revocation created %d keys", b2.created-1)
	}
}
