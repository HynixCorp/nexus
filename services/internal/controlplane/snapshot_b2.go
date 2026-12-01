package controlplane

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
)

const b2APIPath = "/b2api/v4/"

// B2SnapshotIssuer provisions per-world Backblaze application keys.
type B2SnapshotIssuer struct {
	bucketID string
	admin    SnapshotCredentials
	http     *http.Client
	authURL  string
}

func (*B2SnapshotIssuer) provider() string  { return "b2" }
func (i *B2SnapshotIssuer) storage() string { return i.bucketID }

// NewB2SnapshotIssuer configures a bucket-specific writer key issuer.
func NewB2SnapshotIssuer(bucketID string, admin SnapshotCredentials) (*B2SnapshotIssuer, error) {
	if bucketID == "" || admin.AccessKeyID == "" || admin.SecretAccessKey == "" {
		return nil, errors.New("B2 issuer needs a bucket ID and key administration credentials")
	}
	return &B2SnapshotIssuer{
		bucketID: bucketID, admin: admin,
		authURL: "https://api.backblazeb2.com" + b2APIPath + "b2_authorize_account",
		http: &http.Client{Timeout: 8 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}},
	}, nil
}

type b2Session struct {
	AccountID string `json:"accountId"`
	Token     string `json:"authorizationToken"`
	APIInfo   struct {
		Storage struct {
			URL string `json:"apiUrl"`
		} `json:"storageApi"`
	} `json:"apiInfo"`
}

// Issue recovers from interrupted issuance by deleting any earlier keys for the same UID.
func (i *B2SnapshotIssuer) Issue(ctx context.Context, cr *api.MinecraftServer) (SnapshotCredentials, error) {
	prefix := "servers/" + cr.Name + "/"
	if current := cr.Spec.Persistence.SnapshotPrefix; current != "" && strings.TrimSuffix(current, "/")+"/" != prefix {
		return SnapshotCredentials{}, fmt.Errorf("B2 snapshot prefix must be %s", prefix)
	}
	session, err := i.authorize(ctx)
	if err != nil {
		return SnapshotCredentials{}, err
	}
	name := snapshotUser(cr)
	if err := i.deleteKeys(ctx, session, name, issuedSnapshot{Storage: i.bucketID}); err != nil {
		return SnapshotCredentials{}, err
	}
	var result struct {
		ID     string `json:"applicationKeyId"`
		Secret string `json:"applicationKey"`
	}
	err = i.call(ctx, session, "b2_create_key", map[string]any{
		"accountId": session.AccountID, "keyName": name, "bucketIds": []string{i.bucketID}, "namePrefix": prefix,
		"capabilities": []string{"listFiles", "readFiles", "writeFiles", "deleteFiles"},
	}, &result)
	if err != nil {
		return SnapshotCredentials{}, err
	}
	if result.ID == "" || result.Secret == "" {
		return SnapshotCredentials{}, errors.New("B2 returned incomplete snapshot credentials")
	}
	return SnapshotCredentials{AccessKeyID: result.ID, SecretAccessKey: result.Secret}, nil
}

// Revoke removes the keys issued to this MinecraftServer UID: the recorded key
// wherever it is scoped, and any key left in the bucket recorded at issuance.
// Credentials from before the record fall back to the configured bucket.
func (i *B2SnapshotIssuer) Revoke(ctx context.Context, cr *api.MinecraftServer, issued issuedSnapshot) error {
	session, err := i.authorize(ctx)
	if err != nil {
		return err
	}
	if issued.Storage == "" {
		issued.Storage = i.bucketID
	}
	return i.deleteKeys(ctx, session, snapshotUser(cr), issued)
}

func (i *B2SnapshotIssuer) authorize(ctx context.Context) (b2Session, error) {
	var session b2Session
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, i.authURL, nil)
	if err != nil {
		return session, err
	}
	request.SetBasicAuth(i.admin.AccessKeyID, i.admin.SecretAccessKey)
	if err := i.send(request, "b2_authorize_account", &session); err != nil {
		return session, err
	}
	address, err := url.Parse(session.APIInfo.Storage.URL)
	auth, _ := url.Parse(i.authURL)
	if err != nil || address.Scheme != "https" || address.User != nil || address.Path != "" ||
		address.RawQuery != "" || address.Fragment != "" ||
		(address.Host != auth.Host && !strings.HasSuffix(address.Host, ".backblazeb2.com")) ||
		session.AccountID == "" || session.Token == "" {
		return session, errors.New("B2 returned an invalid storage authorization")
	}
	return session, nil
}

// deleteKeys deletes keys carrying the server's UID-derived name that are
// either the recorded key or scoped to exactly the recorded bucket. The name
// requirement keeps a tampered record from deleting an unrelated key.
func (i *B2SnapshotIssuer) deleteKeys(ctx context.Context, session b2Session, name string, issued issuedSnapshot) error {
	for cursor := ""; ; {
		var page struct {
			Next string `json:"nextApplicationKeyId"`
			Keys []struct {
				ID      string   `json:"applicationKeyId"`
				Name    string   `json:"keyName"`
				Buckets []string `json:"bucketIds"`
			} `json:"keys"`
		}
		params := map[string]any{"accountId": session.AccountID, "maxKeyCount": 1000}
		if cursor != "" {
			params["startApplicationKeyId"] = cursor
		}
		if err := i.call(ctx, session, "b2_list_keys", params, &page); err != nil {
			return err
		}
		for _, key := range page.Keys {
			if key.Name != name || key.ID == "" ||
				key.ID != issued.KeyID && !slices.Equal(key.Buckets, []string{issued.Storage}) {
				continue
			}
			if err := i.call(ctx, session, "b2_delete_key", map[string]string{"applicationKeyId": key.ID}, nil); err != nil {
				var apiErr *b2Error
				if !errors.As(err, &apiErr) || apiErr.status != http.StatusBadRequest || apiErr.code != "bad_application_key_id" {
					return err
				}
			}
		}
		if page.Next == "" {
			return nil
		}
		if page.Next == cursor {
			return errors.New("B2 key listing did not advance")
		}
		cursor = page.Next
	}
}

func (i *B2SnapshotIssuer) call(ctx context.Context, session b2Session, operation string, data, result any) error {
	payload, err := json.Marshal(data)
	if err != nil {
		return err
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, session.APIInfo.Storage.URL+b2APIPath+operation,
		bytes.NewReader(payload))
	if err != nil {
		return err
	}
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Authorization", session.Token)
	return i.send(request, operation, result)
}

type b2Error struct {
	operation string
	status    int
	code      string
}

func (e *b2Error) Error() string {
	return fmt.Sprintf("Backblaze %s returned HTTP %d", e.operation, e.status)
}

func (i *B2SnapshotIssuer) send(request *http.Request, operation string, result any) error {
	response, err := i.http.Do(request)
	if err != nil {
		return fmt.Errorf("Backblaze %s request failed: %w", operation, err)
	}
	defer response.Body.Close()
	decoder := json.NewDecoder(io.LimitReader(response.Body, 8<<20))
	if response.StatusCode != http.StatusOK {
		var failure struct {
			Code string `json:"code"`
		}
		_ = decoder.Decode(&failure)
		return &b2Error{operation: operation, status: response.StatusCode, code: failure.Code}
	}
	if result != nil {
		if err := decoder.Decode(result); err != nil {
			return fmt.Errorf("decode Backblaze %s response: %w", operation, err)
		}
	}
	return nil
}
