package controlplane

import (
	"context"
	"encoding/json"
	"slices"
	"testing"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	madmin "github.com/minio/madmin-go/v3"
)

type captureMinIO struct {
	t      *testing.T
	name   string
	calls  []string
	policy []byte
}

func (a *captureMinIO) AddCannedPolicy(_ context.Context, name string, policy []byte) error {
	a.name, a.policy = name, policy
	a.calls = append(a.calls, "policy")
	return nil
}

func (a *captureMinIO) SetUser(_ context.Context, user, secret string, status madmin.AccountStatus) error {
	if user != a.name || len(secret) < 16 || status != madmin.AccountEnabled {
		a.t.Error("incorrect writer user or status")
	}
	a.calls = append(a.calls, "user")
	return nil
}

func (a *captureMinIO) AttachPolicy(_ context.Context, req madmin.PolicyAssociationReq) (madmin.PolicyAssociationResp, error) {
	if req.User != a.name || !slices.Equal(req.Policies, []string{a.name}) || req.Group != "" {
		a.t.Error("incorrect writer policy attachment")
	}
	a.calls = append(a.calls, "attach")
	return madmin.PolicyAssociationResp{}, nil
}

func (a *captureMinIO) RemoveUser(_ context.Context, user string) error {
	if user != a.name {
		a.t.Error("incorrect removed user")
	}
	a.calls = append(a.calls, "remove-user")
	return nil
}

func (a *captureMinIO) RemoveCannedPolicy(_ context.Context, name string) error {
	if name != a.name {
		a.t.Error("incorrect removed policy")
	}
	a.calls = append(a.calls, "remove-policy")
	return nil
}

func TestMinIOWriterPolicyAndRevocation(t *testing.T) {
	t.Parallel()
	admin := &captureMinIO{t: t}
	issuer := &MinIOSnapshotIssuer{admin: admin, bucket: "worlds"}
	cr := credentialServer("world", api.KindPersistent, api.PersistenceSnapshot)
	cr.Spec.Persistence.SnapshotPrefix = "servers/world/"
	credentials, err := issuer.Issue(t.Context(), cr)
	must(t, err)
	if credentials.AccessKeyID != snapshotUser(cr) {
		t.Fatal("expected identity bound to the MinecraftServer UID")
	}
	must(t, issuer.Revoke(t.Context(), cr))
	if !slices.Equal(admin.calls, []string{"policy", "user", "attach", "remove-user", "remove-policy"}) {
		t.Fatalf("MinIO admin calls %v", admin.calls)
	}
	var policy struct {
		Statement []struct {
			Action    []string
			Resource  []string
			Condition map[string]map[string][]string
		}
	}
	must(t, json.Unmarshal(admin.policy, &policy))
	if len(policy.Statement) != 2 ||
		!slices.Equal(policy.Statement[0].Resource, []string{"arn:aws:s3:::worlds"}) ||
		!slices.Equal(policy.Statement[0].Action, []string{"s3:ListBucket"}) ||
		!slices.Equal(policy.Statement[0].Condition["StringLike"]["s3:prefix"], []string{"servers/world/*"}) ||
		!slices.Equal(policy.Statement[1].Resource, []string{"arn:aws:s3:::worlds/servers/world/*"}) {
		t.Fatalf("writer policy escaped its prefix: %s", admin.policy)
	}
	cr.Spec.Persistence.SnapshotPrefix = "servers/another/"
	if _, err := issuer.Issue(t.Context(), cr); err == nil {
		t.Fatal("MinIO issuer accepted a different world prefix")
	}
}
