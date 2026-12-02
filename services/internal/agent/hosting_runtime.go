package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"strings"
	"time"

	"connectrpc.com/connect"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/google/uuid"
)

type hostingBootClient struct {
	client nexusv1connect.AgentHostingServiceClient
	tokens *tokenFile
	report *pb.ReportHostingBootRequest
}

func newHostingBoot(cfg Config, service *localService) *hostingBootClient {
	if !cfg.Snapshot || cfg.PodUID == "" || !cfg.Hosting {
		return nil
	}
	httpClient := &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}}
	return &hostingBootClient{
		client: nexusv1connect.NewAgentHostingServiceClient(httpClient, strings.TrimRight(cfg.Identity.ControlplaneUrl, "/"),
			connect.WithReadMaxBytes(256<<10)),
		tokens: service.matchTokens,
		report: &pb.ReportHostingBootRequest{Id: cfg.Identity.ServerId, PodUid: cfg.PodUID},
	}
}

func (h *hostingBootClient) settings(ctx context.Context) (*pb.GetHostingBootResponse, error) {
	if h.tokens == nil {
		return nil, errors.New("hosting requires a managed workload credential")
	}
	msg := connect.NewRequest(&pb.GetHostingBootRequest{Id: h.report.Id, PodUid: h.report.PodUid})
	msg.Header().Set("Authorization", "Bearer "+h.tokens.current())
	reply, err := h.client.GetHostingBoot(ctx, msg)
	if err != nil {
		return nil, fmt.Errorf("get approved hosting configuration: %w", err)
	}
	return reply.Msg, nil
}

func (h *hostingBootClient) commit(ctx context.Context) error {
	msg := connect.NewRequest(h.report)
	msg.Header().Set("Authorization", "Bearer "+h.tokens.current())
	_, err := h.client.ReportHostingBoot(ctx, msg)
	return err
}

func (r *runtime) prepareHostedActivation(ctx context.Context, job *pb.HostingActivation, previous snapshotManifest) (applied bool, err error) {
	if job.GetJobId() == "" {
		return false, nil
	}
	if value, err := uuid.Parse(job.JobId); err != nil || value.String() != job.JobId {
		return false, errors.New("invalid hosting operation identifier")
	}
	r.hosting.report.JobId = job.JobId
	if previous.HostingOperation == job.JobId {
		return false, nil // A prior process committed the world but lost its RPC reply.
	}
	// A replacement starts with an empty data volume. An interrupted offline
	// activation may leave partial promotion behind; restart from the S3 receipt.
	rootEntries, err := fs.ReadDir(r.data.FS(), ".")
	if err != nil {
		return false, err
	}
	for _, entry := range rootEntries {
		if entry.Name() != internalPrefix+"lock" {
			if err := r.data.RemoveAll(entry.Name()); err != nil {
				return false, err
			}
		}
	}
	if target := job.GetSnapshot(); target != nil {
		stage, err := temporaryRoot(r.data, "restore")
		if err != nil {
			return false, err
		}
		defer stage.close()
		manifest := snapshotManifest{Key: target.Key, Size: target.SizeBytes, SHA256: target.Sha256, CreatedAt: target.CreatedAt.AsTime()}
		if !validSHA(manifest.SHA256) || manifest.Size <= 0 {
			return false, errors.New("missing restore integrity proof")
		}
		if err := r.store.restore(ctx, stage.root, manifest); err != nil {
			if ctx.Err() != nil {
				return false, ctx.Err()
			}
			r.hosting.report.ActivationFailed = true
			return false, nil
		}
		entries, err := fs.ReadDir(stage.root.FS(), ".")
		if err != nil {
			return false, err
		}
		for _, entry := range entries {
			if err := r.data.Rename(stage.name+"/"+entry.Name(), entry.Name()); err != nil {
				return false, err
			}
		}
		return true, nil
	}

	upload, ok := strings.CutPrefix(job.UploadKey, r.store.prefix+"/uploads/")
	id, suffix := strings.CutSuffix(upload, ".zip")
	parsed, parseErr := uuid.Parse(id)
	if !ok || !suffix || parseErr != nil || parsed.String() != id || job.UploadEtag == "" {
		return false, errors.New("invalid world upload location")
	}
	store, ok := r.store.store.(*s3Store)
	if !ok {
		return false, errors.New("world import requires S3 storage")
	}
	stage, err := temporaryRoot(r.data, "import")
	if err != nil {
		return false, err
	}
	defer stage.close()
	body, err := store.getWorldUpload(ctx, r.store.bucket, job.UploadKey, job.UploadEtag, job.UploadBytes)
	if err == nil {
		// Require enough room for the new world and a bounded ZIP spool. The
		// previous world is reconstructed separately from the committed snapshot.
		err = extractWorldUpload(ctx, body, stage.root, job.UploadBytes, min(job.UploadBytes*12, 3<<30))
		body.Close()
	}
	if errors.Is(err, errInvalidWorldUpload) {
		r.hosting.report.ActivationFailed = true
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if previous.Key != "" {
		if err := r.store.restore(ctx, r.data, previous); err != nil {
			return false, err
		}
	}
	level, err := offlineWorldName(r.data)
	if err != nil {
		return false, err
	}
	return true, replaceOfflineWorld(r.data, level, stage)
}

func (s snapshots) pinnedSnapshots(ctx context.Context, keys []string) (map[string]bool, error) {
	pinned := make(map[string]bool)
	for _, key := range keys {
		name, ok := strings.CutPrefix(key, s.prefix+"/points/")
		id, suffix := strings.CutSuffix(name, ".json")
		if !ok || !suffix || strings.Contains(name, "/") {
			continue
		}
		if id != "rollback" {
			parsed, err := uuid.Parse(id)
			if err != nil || parsed.String() != id {
				continue
			}
		}
		body, err := s.store.get(ctx, s.bucket, key)
		if errors.Is(err, errObjectMissing) {
			continue
		}
		if err != nil {
			return nil, err
		}
		raw, err := io.ReadAll(io.LimitReader(body, (16<<10)+1))
		body.Close()
		var manifest snapshotManifest
		if err != nil || len(raw) > 16<<10 || json.Unmarshal(raw, &manifest) != nil {
			return nil, errors.New("invalid restore point")
		}
		if _, err := s.snapshotTime(manifest.Key); err != nil {
			return nil, err
		}
		pinned[manifest.Key] = true
	}
	return pinned, nil
}
