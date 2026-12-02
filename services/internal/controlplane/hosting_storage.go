package controlplane

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"path"
	"strconv"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/smithy-go"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const hostingLinkTTL = 5 * time.Minute

type hostingManifest struct {
	Key           string    `json:"key"`
	Size          int64     `json:"size"`
	SHA256        string    `json:"sha256"`
	CreatedAt     time.Time `json:"created_at"`
	Uninitialized bool      `json:"uninitialized,omitempty"`
}

func (m hostingManifest) ref() *v1.HostingSnapshotRef {
	return &v1.HostingSnapshotRef{Key: m.Key, SizeBytes: m.Size, Sha256: m.SHA256, CreatedAt: timestamppb.New(m.CreatedAt)}
}

type hostingStorage struct {
	bucket, prefix string
	s3             *s3.Client
	signer         *s3.PresignClient
}

func (s *Service) hostingStorage(ctx context.Context, record serverRecord) (hostingStorage, error) {
	target := record.SnapshotTarget
	if target.Bucket == "" {
		target = s.snapshotTarget
	}
	if target.Bucket == "" || record.SnapshotPrefix != snapshotPrefix(record.Server.Id) {
		return hostingStorage{}, rpcError(connect.CodeFailedPrecondition, "world snapshot storage is unavailable")
	}
	var secret core.Secret
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: "nexus-snapshot-" + record.Server.Id}
	if err := s.kube.Get(ctx, key, &secret); err != nil {
		return hostingStorage{}, rpcError(connect.CodeUnavailable, "world snapshot credentials are unavailable")
	}
	access, password := string(secret.Data["AWS_ACCESS_KEY_ID"]), string(secret.Data["AWS_SECRET_ACCESS_KEY"])
	owner := &api.MinecraftServer{ObjectMeta: metav1.ObjectMeta{Name: record.Server.Id, UID: types.UID(record.KubeUID)}}
	if !record.Managed || record.KubeUID == "" || !ownedCredential(&secret, owner) || access == "" || password == "" {
		return hostingStorage{}, rpcError(connect.CodeUnavailable, "world snapshot credentials are unavailable")
	}
	region := target.Region
	if region == "" {
		region = "us-east-1"
	}
	config := aws.Config{Region: region, Credentials: aws.NewCredentialsCache(credentials.NewStaticCredentialsProvider(access, password, ""))}
	makeClient := func(endpoint string) *s3.Client {
		return s3.NewFromConfig(config, func(opts *s3.Options) {
			if endpoint != "" {
				opts.BaseEndpoint, opts.UsePathStyle = aws.String(endpoint), true
			}
			opts.RequestChecksumCalculation = aws.RequestChecksumCalculationWhenRequired
			opts.ResponseChecksumValidation = aws.ResponseChecksumValidationWhenRequired
		})
	}
	endpoint := target.Endpoint
	if s.hosting.publicS3 != "" {
		// A public alias only applies to the current store. Never sign an old
		// bucket's keys against a different deployment's endpoint.
		if target.Endpoint != s.snapshotTarget.Endpoint || target.Bucket != s.snapshotTarget.Bucket || target.Region != s.snapshotTarget.Region {
			return hostingStorage{}, rpcError(connect.CodeFailedPrecondition, "world storage needs migration before it can use hosting tools")
		}
		endpoint = s.hosting.publicS3
	}
	return hostingStorage{
		bucket: target.Bucket, prefix: record.SnapshotPrefix, s3: makeClient(target.Endpoint),
		signer: s3.NewPresignClient(makeClient(endpoint)),
	}, nil
}

func publicHostingURL(value string) bool {
	u, err := url.Parse(value)
	return err == nil && u.Scheme == "https" && u.Host != "" && u.User == nil &&
		u.RawQuery == "" && u.Fragment == "" && (u.Path == "" || u.Path == "/")
}

func (h hostingStorage) archiveKey(id string) string {
	stamp, err := time.Parse(time.RFC3339Nano, id)
	if err != nil || stamp.UTC().Format(time.RFC3339Nano) != id {
		return ""
	}
	return h.prefix + "snapshots/" + id + ".tar.zst"
}

func (h hostingStorage) manifest(ctx context.Context, key string) (hostingManifest, error) {
	var m hostingManifest
	body, err := h.s3.GetObject(ctx, &s3.GetObjectInput{Bucket: &h.bucket, Key: &key})
	if err != nil {
		return m, err
	}
	defer body.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(body.Body, 16<<10))
	if err != nil {
		return m, err
	}
	if err := json.Unmarshal(raw, &m); err != nil {
		return m, err
	}
	hash, err := hex.DecodeString(m.SHA256)
	id := strings.TrimSuffix(path.Base(m.Key), ".tar.zst")
	if len(raw) == 16<<10 || h.archiveKey(id) == "" || h.archiveKey(id) != m.Key ||
		err != nil || len(hash) != 32 || m.Size <= 0 || m.Size > 64<<30 || m.CreatedAt.IsZero() {
		return m, errors.New("invalid world snapshot manifest")
	}
	return m, nil
}

func (h hostingStorage) writePoint(ctx context.Context, id string, m hostingManifest) error {
	raw, err := json.Marshal(m)
	if err != nil {
		return err
	}
	key := h.prefix + "points/" + id + ".json"
	_, err = h.s3.PutObject(ctx, &s3.PutObjectInput{Bucket: &h.bucket, Key: &key, Body: bytes.NewReader(raw)})
	return err
}

func (h hostingStorage) objects(ctx context.Context, subprefix string) ([]string, error) {
	prefix := h.prefix + subprefix
	pages := s3.NewListObjectsV2Paginator(h.s3, &s3.ListObjectsV2Input{Bucket: &h.bucket, Prefix: &prefix})
	var keys []string
	for pages.HasMorePages() {
		page, err := pages.NextPage(ctx)
		if err != nil {
			return nil, err
		}
		for _, object := range page.Contents {
			if key, ok := strings.CutPrefix(aws.ToString(object.Key), prefix); ok && !strings.Contains(key, "/") {
				keys = append(keys, key)
			}
		}
	}
	return keys, nil
}

func (h hostingStorage) resolveSnapshot(ctx context.Context, id string) (hostingManifest, string, error) {
	if id == "rollback" || validHostingID(id) {
		m, err := h.manifest(ctx, h.prefix+"points/"+id+".json")
		return m, m.Key, err
	}
	key := h.archiveKey(id)
	if key == "" {
		return hostingManifest{}, "", invalid("invalid snapshot identifier")
	}
	m, err := h.manifest(ctx, key+".json")
	if storageMissing(err) {
		latest, readErr := h.manifest(ctx, h.prefix+"latest.json")
		if readErr == nil && latest.Key == key {
			return latest, key, nil
		}
		// Older archives predate the individual integrity manifests.
		return hostingManifest{}, key, nil
	}
	if err == nil && m.Key != key {
		return hostingManifest{}, "", errors.New("snapshot manifest names a different archive")
	}
	return m, key, err
}

func (h hostingStorage) download(ctx context.Context, key string) (string, error) {
	if _, err := h.s3.HeadObject(ctx, &s3.HeadObjectInput{Bucket: &h.bucket, Key: &key}); err != nil {
		return "", err
	}
	out, err := h.signer.PresignGetObject(ctx, &s3.GetObjectInput{
		Bucket: &h.bucket, Key: &key, ResponseContentDisposition: aws.String(`attachment; filename="nexus-world.tar.zst"`),
	}, s3.WithPresignExpires(hostingLinkTTL))
	if err != nil {
		return "", err
	}
	if !strings.HasPrefix(out.URL, "https://") {
		return "", errors.New("the S3 download endpoint requires HTTPS")
	}
	return out.URL, nil
}

func (h hostingStorage) upload(ctx context.Context, key string, size int64) (string, error) {
	out, err := h.signer.PresignPutObject(ctx, &s3.PutObjectInput{
		Bucket: &h.bucket, Key: &key, ContentLength: &size,
	}, s3.WithPresignExpires(hostingLinkTTL))
	if err != nil {
		return "", err
	}
	if !strings.HasPrefix(out.URL, "https://") || out.SignedHeader.Get("Content-Length") != strconv.FormatInt(size, 10) {
		return "", errors.New("S3 upload signature must bind its HTTPS endpoint and exact content length")
	}
	return out.URL, nil
}

func (h hostingStorage) uploadETag(ctx context.Context, key string, size int64) (string, error) {
	head, err := h.s3.HeadObject(ctx, &s3.HeadObjectInput{Bucket: &h.bucket, Key: &key})
	if err != nil {
		return "", err
	}
	if aws.ToInt64(head.ContentLength) != size || aws.ToString(head.ETag) == "" {
		return "", rpcError(connect.CodeFailedPrecondition, "the uploaded file does not match its reserved size")
	}
	return *head.ETag, nil
}

func storageMissing(err error) bool {
	var apiErr smithy.APIError
	return errors.As(err, &apiErr) && (apiErr.ErrorCode() == "NoSuchKey" || apiErr.ErrorCode() == "NotFound")
}

func validHostingID(id string) bool {
	parsed, err := uuid.Parse(id)
	return err == nil && parsed != uuid.Nil && parsed.String() == id
}

func hostingStorageError(err error) error {
	if storageMissing(err) {
		return rpcError(connect.CodeNotFound, "world archive was not found")
	}
	var rpc *connect.Error
	if errors.As(err, &rpc) {
		return err
	}
	// SDK errors can contain signed request URLs and credentials.
	return rpcError(connect.CodeUnavailable, "world storage request failed")
}

func (h hostingStorage) deleteObject(ctx context.Context, key string) error {
	if !strings.HasPrefix(key, h.prefix+"points/") && !strings.HasPrefix(key, h.prefix+"uploads/") {
		return fmt.Errorf("unexpected hosting object kind")
	}
	if _, err := h.s3.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: &h.bucket, Key: &key}); err != nil {
		return err
	}
	// Remove older versions when the provider exposes version listing.
	pages := s3.NewListObjectVersionsPaginator(h.s3, &s3.ListObjectVersionsInput{Bucket: &h.bucket, Prefix: &key})
	for pages.HasMorePages() {
		page, err := pages.NextPage(ctx)
		if err != nil {
			var apiErr smithy.APIError
			if errors.As(err, &apiErr) && (apiErr.ErrorCode() == "NotImplemented" || apiErr.ErrorCode() == "AccessDenied") {
				return nil
			}
			return err
		}
		for _, version := range page.Versions {
			if aws.ToString(version.Key) == key {
				if _, err := h.s3.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: &h.bucket, Key: &key, VersionId: version.VersionId}); err != nil {
					return err
				}
			}
		}
		for _, marker := range page.DeleteMarkers {
			if aws.ToString(marker.Key) == key {
				if _, err := h.s3.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: &h.bucket, Key: &key, VersionId: marker.VersionId}); err != nil {
					return err
				}
			}
		}
	}
	return nil
}
