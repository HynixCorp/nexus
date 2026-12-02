package controlplane

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strings"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	madmin "github.com/minio/madmin-go/v3"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

type minioAdmin interface {
	AddCannedPolicy(context.Context, string, []byte) error
	SetUser(context.Context, string, string, madmin.AccountStatus) error
	AttachPolicy(context.Context, madmin.PolicyAssociationReq) (madmin.PolicyAssociationResp, error)
	RemoveUser(context.Context, string) error
	RemoveCannedPolicy(context.Context, string) error
}

// MinIOSnapshotIssuer provisions and revokes per-server MinIO users and policies.
type MinIOSnapshotIssuer struct {
	bucket string
	admin  minioAdmin
}

// minioPolicyRevision changes whenever snapshotPolicy grants different actions.
const minioPolicyRevision = "2"

func (*MinIOSnapshotIssuer) provider() string       { return "minio" }
func (i *MinIOSnapshotIssuer) storage() string      { return i.bucket }
func (*MinIOSnapshotIssuer) policyRevision() string { return minioPolicyRevision }

var bucketName = regexp.MustCompile(`^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$`)

// NewMinIOSnapshotIssuer connects the issuer to MinIO's administrative API.
func NewMinIOSnapshotIssuer(endpoint, bucket string, admin SnapshotCredentials) (*MinIOSnapshotIssuer, error) {
	address, err := url.Parse(endpoint)
	if err != nil || address.Hostname() == "" || address.Scheme != "http" && address.Scheme != "https" ||
		address.User != nil || address.RawQuery != "" || address.Fragment != "" || address.Path != "" && address.Path != "/" {
		return nil, errors.New("MinIO issuer needs an HTTP(S) endpoint without a path or credentials")
	}
	if !bucketName.MatchString(bucket) || admin.AccessKeyID == "" || admin.SecretAccessKey == "" {
		return nil, errors.New("MinIO issuer needs a valid bucket and administrative credentials")
	}
	resource, err := madmin.NewWithOptions(address.Host, &madmin.Options{
		Creds:  credentials.NewStaticV4(admin.AccessKeyID, admin.SecretAccessKey, ""),
		Secure: address.Scheme == "https",
	})
	if err != nil {
		return nil, fmt.Errorf("create MinIO administrator: %w", err)
	}
	return &MinIOSnapshotIssuer{bucket: bucket, admin: resource}, nil
}

// Issue sets up a new writer authorized only for the server's object prefix.
func (i *MinIOSnapshotIssuer) Issue(ctx context.Context, cr *api.MinecraftServer) (SnapshotCredentials, error) {
	prefix := "servers/" + cr.Name
	if p := cr.Spec.Persistence.SnapshotPrefix; p != "" && strings.TrimSuffix(p, "/") != prefix {
		return SnapshotCredentials{}, fmt.Errorf("MinIO snapshot prefix must be %s/", prefix)
	}
	policy, err := snapshotPolicy(i.bucket, prefix)
	if err != nil {
		return SnapshotCredentials{}, err
	}
	name := snapshotUser(cr)
	credentials := SnapshotCredentials{AccessKeyID: name, SecretAccessKey: rand.Text()}
	if err := i.admin.AddCannedPolicy(ctx, name, policy); err != nil {
		return SnapshotCredentials{}, fmt.Errorf("create MinIO snapshot policy: %w", err)
	}
	if err := i.admin.SetUser(ctx, name, credentials.SecretAccessKey, madmin.AccountEnabled); err != nil {
		return SnapshotCredentials{}, fmt.Errorf("create MinIO snapshot user: %w", err)
	}
	if _, err := i.admin.AttachPolicy(ctx, madmin.PolicyAssociationReq{User: name, Policies: []string{name}}); err != nil &&
		madmin.ToErrorResponse(err).Code != "XMinioAdminPolicyChangeAlreadyApplied" {
		return SnapshotCredentials{}, fmt.Errorf("attach MinIO snapshot policy: %w", err)
	}
	return credentials, nil
}

// RefreshPolicy replaces the policy of an already issued writer in place.
func (i *MinIOSnapshotIssuer) RefreshPolicy(ctx context.Context, cr *api.MinecraftServer) error {
	policy, err := snapshotPolicy(i.bucket, "servers/"+cr.Name)
	if err != nil {
		return err
	}
	if err := i.admin.AddCannedPolicy(ctx, snapshotUser(cr), policy); err != nil {
		return fmt.Errorf("refresh MinIO snapshot policy: %w", err)
	}
	return nil
}

// Revoke removes the server user first, then its now-unattached policy. Both
// are named after the MinecraftServer UID, whichever bucket they were scoped to.
func (i *MinIOSnapshotIssuer) Revoke(ctx context.Context, cr *api.MinecraftServer, _ issuedSnapshot) error {
	name := snapshotUser(cr)
	if err := i.admin.RemoveUser(ctx, name); err != nil && madmin.ToErrorResponse(err).Code != "XMinioAdminNoSuchUser" {
		return fmt.Errorf("revoke MinIO snapshot user: %w", err)
	}
	if err := i.admin.RemoveCannedPolicy(ctx, name); err != nil && madmin.ToErrorResponse(err).Code != "XMinioAdminNoSuchPolicy" {
		return fmt.Errorf("remove MinIO snapshot policy: %w", err)
	}
	return nil
}

func snapshotUser(cr *api.MinecraftServer) string {
	id := sha256.Sum256([]byte(string(cr.UID)))
	return "nexus-" + hex.EncodeToString(id[:16])
}

// snapshotPolicy confines a writer to one world prefix. Listing and deleting
// object versions let the agent remove pruned archives from versioned buckets
// instead of leaving delete markers above billable data.
func snapshotPolicy(bucket, prefix string) ([]byte, error) {
	bucketARN := "arn:aws:s3:::" + bucket
	return json.Marshal(map[string]any{
		"Version": "2012-10-17",
		"Statement": []map[string]any{
			{"Effect": "Allow", "Action": []string{"s3:ListBucket", "s3:ListBucketVersions"}, "Resource": []string{bucketARN},
				"Condition": map[string]any{"StringLike": map[string]any{
					"s3:prefix": []string{prefix + "/*"},
				}}},
			{"Effect": "Allow", "Action": []string{"s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:DeleteObjectVersion",
				"s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"},
				"Resource": []string{bucketARN + "/" + prefix + "/*"}},
		},
	})
}
