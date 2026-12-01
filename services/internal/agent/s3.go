package agent

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/aws/aws-sdk-go-v2/aws"
	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/feature/s3/transfermanager"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/smithy-go"
	smithyhttp "github.com/aws/smithy-go/transport/http"
)

var errObjectMissing = errors.New("object does not exist")

type objectStore interface {
	get(context.Context, string, string) (io.ReadCloser, error)
	upload(context.Context, string, string, io.Reader) error
	put(context.Context, string, string, []byte) error
	list(context.Context, string, string) ([]string, error)
	delete(context.Context, string, string) error
}

type s3Store struct {
	client   *s3.Client
	transfer *transfermanager.Client
}

// ManifestReader reads validated snapshot references with the operator's ambient S3 identity.
func ManifestReader(ctx context.Context, endpoint, region string) (func(context.Context, string, string) (api.SnapshotRef, error), error) {
	store, err := newS3Store(ctx, Config{S3Endpoint: endpoint, S3Region: region})
	if err != nil {
		return nil, err
	}
	return func(ctx context.Context, bucket, prefix string) (api.SnapshotRef, error) {
		m, err := (snapshots{store: store, bucket: bucket, prefix: strings.TrimSuffix(prefix, "/")}).latest(ctx)
		return m.ref(), err
	}, nil
}

func newS3Store(ctx context.Context, cfg Config, credentials ...func(*awsconfig.LoadOptions) error) (*s3Store, error) {
	if cfg.S3Endpoint != "" {
		endpoint, err := url.Parse(cfg.S3Endpoint)
		if err != nil || endpoint.Host == "" || (endpoint.Scheme != "https" && endpoint.Scheme != "http") {
			return nil, fmt.Errorf("invalid NEXUS_S3_ENDPOINT")
		}
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.ResponseHeaderTimeout = 30 * time.Second
	options := []func(*awsconfig.LoadOptions) error{awsconfig.WithRegion(cfg.S3Region),
		awsconfig.WithHTTPClient(&http.Client{Transport: transport}),
	}
	awsCfg, err := awsconfig.LoadDefaultConfig(ctx, append(options, credentials...)...)
	if err != nil {
		return nil, fmt.Errorf("configure S3: %w", err)
	}
	client := s3.NewFromConfig(awsCfg, func(o *s3.Options) {
		if cfg.S3Endpoint != "" {
			o.BaseEndpoint = aws.String(cfg.S3Endpoint)
			o.UsePathStyle = true
		}
		o.RequestChecksumCalculation = aws.RequestChecksumCalculationWhenRequired
		o.ResponseChecksumValidation = aws.ResponseChecksumValidationWhenRequired
	})
	return &s3Store{
		client: client,
		transfer: transfermanager.New(client, func(o *transfermanager.Options) {
			o.PartSizeBytes = 8 << 20
			o.MultipartUploadThreshold = 8 << 20
			o.Concurrency = 2
			o.FailTimeout = 3 * time.Second
			o.RequestChecksumCalculation = aws.RequestChecksumCalculationWhenRequired
		}),
	}, nil
}

func (s *s3Store) get(ctx context.Context, bucket, key string) (io.ReadCloser, error) {
	output, err := s.client.GetObject(ctx, &s3.GetObjectInput{Bucket: &bucket, Key: &key})
	if err != nil {
		var apiError smithy.APIError
		if errors.As(err, &apiError) && apiError.ErrorCode() == "NoSuchKey" {
			return nil, fmt.Errorf("%s: %w", key, errObjectMissing)
		}
		return nil, err
	}
	return output.Body, nil
}

func (s *s3Store) upload(ctx context.Context, bucket, key string, body io.Reader) error {
	_, err := s.transfer.UploadObject(ctx, &transfermanager.UploadObjectInput{
		Bucket: &bucket, Key: &key, Body: body, ContentType: aws.String("application/zstd"),
	})
	return err
}

func (s *s3Store) put(ctx context.Context, bucket, key string, body []byte) error {
	_, err := s.client.PutObject(ctx, &s3.PutObjectInput{
		Bucket: &bucket, Key: &key, Body: bytes.NewReader(body), ContentType: aws.String("application/json"),
	})
	return err
}

func (s *s3Store) list(ctx context.Context, bucket, prefix string) ([]string, error) {
	var keys []string
	pages := s3.NewListObjectsV2Paginator(s.client, &s3.ListObjectsV2Input{Bucket: &bucket, Prefix: &prefix})
	for pages.HasMorePages() {
		page, err := pages.NextPage(ctx)
		if err != nil {
			return nil, err
		}
		for _, obj := range page.Contents {
			keys = append(keys, aws.ToString(obj.Key))
		}
	}
	return keys, nil
}

// delete permanently removes one object. On a versioned bucket a plain delete
// only adds a delete marker and every earlier version stays billable, so each
// version of the key is deleted by its ID.
func (s *s3Store) delete(ctx context.Context, bucket, key string) error {
	return s.purge(ctx, bucket, key, true)
}

// SnapshotPurger returns a function that permanently removes every object
// version beneath a deleted world's prefix and confirms that none remains.
// With nil credentials it uses the ambient AWS identity.
func SnapshotPurger(ctx context.Context, endpoint, region string, credentials aws.CredentialsProvider) (func(context.Context, string, string) error, error) {
	var options []func(*awsconfig.LoadOptions) error
	if credentials != nil {
		options = append(options, awsconfig.WithCredentialsProvider(credentials))
	}
	store, err := newS3Store(ctx, Config{S3Endpoint: endpoint, S3Region: region}, options...)
	if err != nil {
		return nil, err
	}
	return func(ctx context.Context, bucket, prefix string) error {
		id, found := strings.CutPrefix(prefix, "servers/")
		id, slash := strings.CutSuffix(id, "/")
		if bucket == "" || !found || !slash || id == "" || strings.Contains(id, "/") {
			return errors.New("snapshot cleanup requires a bucket and a single server prefix")
		}
		return store.purge(ctx, bucket, prefix, false)
	}, nil
}

type objectVersion struct {
	key, version string
	latest       bool
}

// purge deletes every version and delete marker of one key (exact) or of all
// keys beneath a prefix. Stores without object versions get plain deletes.
func (s *s3Store) purge(ctx context.Context, bucket, prefix string, exact bool) error {
	versions, err := s.versions(ctx, bucket, prefix, 0)
	switch {
	case err == nil:
	case unsupported(err), exact && denied(err):
		// A scoped writer may lack permission to list versions. Its retention
		// delete still hides the object, and the bucket's lifecycle rule
		// expires hidden versions. A prefix purge instead reports the denial.
		return s.purgeUnversioned(ctx, bucket, prefix, exact)
	default:
		return err
	}
	// Remove the current version or delete marker last, so an interrupted
	// purge leaves the key listed for the next attempt.
	slices.SortStableFunc(versions, func(a, b objectVersion) int {
		switch {
		case a.latest == b.latest:
			return 0
		case a.latest:
			return 1
		default:
			return -1
		}
	})
	for _, version := range versions {
		if exact && version.key != prefix {
			continue
		}
		id := &version.version
		if version.version == "" {
			id = nil
		}
		err := s.deleteVersion(ctx, bucket, version.key, id)
		if err != nil && exact && id != nil && denied(err) {
			err = s.deleteVersion(ctx, bucket, version.key, nil)
		}
		if err != nil {
			return err
		}
	}
	if exact {
		return nil
	}
	remaining, err := s.versions(ctx, bucket, prefix, 1)
	if err == nil && len(remaining) > 0 {
		err = fmt.Errorf("objects remain beneath %s", prefix)
	}
	return err
}

// versions lists object versions and delete markers beneath a prefix. A
// positive limit stops after the first page that returns anything.
func (s *s3Store) versions(ctx context.Context, bucket, prefix string, limit int32) ([]objectVersion, error) {
	input := &s3.ListObjectVersionsInput{Bucket: &bucket, Prefix: &prefix}
	if limit > 0 {
		input.MaxKeys = &limit
	}
	var versions []objectVersion
	pages := s3.NewListObjectVersionsPaginator(s.client, input)
	for pages.HasMorePages() && (limit == 0 || len(versions) == 0) {
		page, err := pages.NextPage(ctx)
		if err != nil {
			return nil, err
		}
		for _, version := range page.Versions {
			versions = append(versions, objectVersion{aws.ToString(version.Key), aws.ToString(version.VersionId), aws.ToBool(version.IsLatest)})
		}
		for _, marker := range page.DeleteMarkers {
			versions = append(versions, objectVersion{aws.ToString(marker.Key), aws.ToString(marker.VersionId), aws.ToBool(marker.IsLatest)})
		}
	}
	// A store may match the prefix loosely. Never touch a key outside it.
	return slices.DeleteFunc(versions, func(version objectVersion) bool { return !strings.HasPrefix(version.key, prefix) }), nil
}

// unsupported reports that the store has no object-version listing (for example R2).
func unsupported(err error) bool {
	var apiError smithy.APIError
	var response *smithyhttp.ResponseError
	return errors.As(err, &apiError) && apiError.ErrorCode() == "NotImplemented" ||
		errors.As(err, &response) && response.HTTPStatusCode() == http.StatusNotImplemented
}

func denied(err error) bool {
	var apiError smithy.APIError
	var response *smithyhttp.ResponseError
	return errors.As(err, &apiError) && apiError.ErrorCode() == "AccessDenied" ||
		errors.As(err, &response) && response.HTTPStatusCode() == http.StatusForbidden
}

func (s *s3Store) purgeUnversioned(ctx context.Context, bucket, prefix string, exact bool) error {
	if exact {
		return s.deleteVersion(ctx, bucket, prefix, nil)
	}
	keys, err := s.list(ctx, bucket, prefix)
	if err != nil {
		return err
	}
	for _, key := range keys {
		if strings.HasPrefix(key, prefix) {
			if err := s.deleteVersion(ctx, bucket, key, nil); err != nil {
				return err
			}
		}
	}
	remaining, err := s.list(ctx, bucket, prefix)
	if err == nil && len(remaining) > 0 {
		err = fmt.Errorf("objects remain beneath %s", prefix)
	}
	return err
}

func (s *s3Store) deleteVersion(ctx context.Context, bucket, key string, version *string) error {
	_, err := s.client.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: &bucket, Key: &key, VersionId: version})
	var apiError smithy.APIError
	if errors.As(err, &apiError) && (apiError.ErrorCode() == "NoSuchVersion" || apiError.ErrorCode() == "NoSuchKey") {
		return nil
	}
	return err
}
