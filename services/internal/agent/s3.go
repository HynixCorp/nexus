package agent

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/feature/s3/transfermanager"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/smithy-go"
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

func (s *s3Store) delete(ctx context.Context, bucket, key string) error {
	_, err := s.client.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: &bucket, Key: &key})
	return err
}
