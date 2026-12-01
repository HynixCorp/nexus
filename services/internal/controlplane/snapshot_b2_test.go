package controlplane

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

func TestB2IssuesAndRevokesOnlyScopedKeys(t *testing.T) {
	t.Parallel()
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	name := snapshotUser(cr)
	var server *httptest.Server
	deleted := make(chan string, 4)
	server = httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		write := func(value any) { _ = json.NewEncoder(w).Encode(value) }
		switch strings.TrimPrefix(r.URL.Path, b2APIPath) {
		case "b2_authorize_account":
			id, key, ok := r.BasicAuth()
			if r.Method != http.MethodGet || !ok || id != "admin-key" || key != "admin-secret" {
				t.Error("incorrect B2 Basic authorization")
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			write(map[string]any{
				"accountId": "test-account", "authorizationToken": "test-token",
				"apiInfo": map[string]any{"storageApi": map[string]string{"apiUrl": server.URL}},
			})
		case "b2_list_keys", "b2_create_key", "b2_delete_key":
			if r.Method != http.MethodPost || r.Header.Get("Authorization") != "test-token" {
				t.Error("incorrect native API request")
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			switch strings.TrimPrefix(r.URL.Path, b2APIPath) {
			case "b2_list_keys":
				var req struct {
					Account string `json:"accountId"`
					Cursor  string `json:"startApplicationKeyId"`
				}
				if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Account != "test-account" {
					t.Error("incorrect list request")
				}
				if req.Cursor == "" {
					write(map[string]any{"nextApplicationKeyId": "page-2", "keys": []map[string]any{
						{"keyName": name, "applicationKeyId": "foreign-bucket", "bucketIds": []string{"other-bucket"}},
					}})
				} else {
					if req.Cursor != "page-2" {
						t.Error("incorrect pagination cursor")
					}
					write(map[string]any{"keys": []map[string]any{
						{"keyName": name, "applicationKeyId": "same-world", "bucketIds": []string{"snapshot-bucket"}},
						{"keyName": "unrelated", "applicationKeyId": "other-world", "bucketIds": []string{"snapshot-bucket"}},
					}})
				}
			case "b2_create_key":
				var req struct {
					Account      string   `json:"accountId"`
					KeyName      string   `json:"keyName"`
					Prefix       string   `json:"namePrefix"`
					Buckets      []string `json:"bucketIds"`
					Capabilities []string `json:"capabilities"`
				}
				if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Account != "test-account" ||
					req.KeyName != name || req.Prefix != "servers/world/" ||
					!slices.Equal(req.Buckets, []string{"snapshot-bucket"}) ||
					!slices.Equal(req.Capabilities, []string{"listFiles", "readFiles", "writeFiles", "deleteFiles"}) {
					t.Errorf("unexpected key scope: %#v", req)
				}
				write(map[string]string{"applicationKeyId": "writer-id", "applicationKey": "writer-secret"})
			case "b2_delete_key":
				var req map[string]string
				if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
					t.Error("incorrect delete request")
				}
				deleted <- req["applicationKeyId"]
				write(map[string]string{"applicationKeyId": req["applicationKeyId"]})
			}
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(server.Close)
	issuer, err := NewB2SnapshotIssuer("snapshot-bucket", SnapshotCredentials{"admin-key", "admin-secret"})
	must(t, err)
	issuer.http = server.Client()
	issuer.authURL = server.URL + b2APIPath + "b2_authorize_account"

	credentials, err := issuer.Issue(t.Context(), cr)
	must(t, err)
	if credentials != (SnapshotCredentials{"writer-id", "writer-secret"}) {
		t.Fatal("unexpected issued credentials")
	}
	must(t, issuer.Revoke(t.Context(), cr))
	for range 2 {
		select {
		case id := <-deleted:
			if id != "same-world" {
				t.Fatalf("deleted another world's B2 key %q", id)
			}
		default:
			t.Fatal("did not revoke the matching world key")
		}
	}
	if len(deleted) != 0 {
		t.Fatal("additional B2 keys were deleted")
	}
	cr.Spec.Persistence.SnapshotPrefix = "servers/other/"
	if _, err := issuer.Issue(t.Context(), cr); err == nil {
		t.Fatal("B2 issuer accepted a custom prefix")
	}
}
