package controlplane

import (
	"cmp"
	"context"
	"errors"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/types/known/timestamppb"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	hostingStopping  = v1.HostingJobPhase_HOSTING_JOB_PHASE_STOPPING
	hostingPreparing = v1.HostingJobPhase_HOSTING_JOB_PHASE_PREPARING
	hostingStarting  = v1.HostingJobPhase_HOSTING_JOB_PHASE_STARTING
	hostingComplete  = v1.HostingJobPhase_HOSTING_JOB_PHASE_COMPLETE
	hostingFailed    = v1.HostingJobPhase_HOSTING_JOB_PHASE_FAILED
	hostingJobTTL    = 30 * time.Minute
	hostingUploadTTL = 10 * time.Minute
)

func (s *Service) ownerStorage(ctx context.Context, id, actor string) (hostingAccess, hostingStorage, error) {
	if !hostingOwnerToolsAllowed(identity(ctx)) {
		return hostingAccess{}, hostingStorage{}, rpcError(connect.CodePermissionDenied, "use the dashboard to manage world snapshots")
	}
	a, err := s.hostingRead(ctx, id, actor, true)
	if err != nil {
		return a, hostingStorage{}, err
	}
	storage, err := s.hostingStorage(ctx, a.server)
	return a, storage, err
}

// ListHostingSnapshots lists retained automatic snapshots and pinned restore points.
func (s *Service) ListHostingSnapshots(ctx context.Context, req *connect.Request[v1.ListHostingSnapshotsRequest]) (*connect.Response[v1.ListHostingSnapshotsResponse], error) {
	_, storage, err := s.ownerStorage(ctx, req.Msg.Id, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	out := new(v1.ListHostingSnapshotsResponse)
	keys, err := storage.objects(ctx, "snapshots/")
	if err != nil {
		return nil, hostingStorageError(err)
	}
	linked := map[string]*v1.HostingSnapshot{}
	points, err := storage.objects(ctx, "points/")
	if err != nil {
		return nil, hostingStorageError(err)
	}
	for _, file := range points {
		id, ok := strings.CutSuffix(file, ".json")
		if !ok || id != "rollback" && !validHostingID(id) {
			continue
		}
		m, key, err := storage.resolveSnapshot(ctx, id)
		if storageMissing(err) {
			continue
		}
		if err != nil {
			return nil, hostingStorageError(err)
		}
		point := &v1.HostingSnapshot{Id: id, SizeBytes: m.Size, CreatedAt: timestamppb.New(m.CreatedAt),
			RestorePoint: true, Restorable: !m.Uninitialized, Rollback: id == "rollback"}
		out.Snapshots = append(out.Snapshots, point)
		linked[key] = point
	}
	catalog := map[string]bool{}
	for _, file := range keys {
		if base, ok := strings.CutSuffix(file, ".tar.zst.json"); ok {
			catalog[base] = true
		}
	}
	latest, err := storage.manifest(ctx, storage.prefix+"latest.json")
	if err != nil && !storageMissing(err) {
		return nil, hostingStorageError(err)
	}
	for _, file := range keys {
		id, ok := strings.CutSuffix(file, ".tar.zst")
		key := storage.archiveKey(id)
		if !ok || key == "" || linked[key] != nil {
			continue
		}
		stamp, _ := time.Parse(time.RFC3339Nano, id)
		snapshot := &v1.HostingSnapshot{Id: id, CreatedAt: timestamppb.New(stamp), Restorable: catalog[id]}
		if latest.Key == key {
			snapshot.SizeBytes, snapshot.Restorable = latest.Size, !latest.Uninitialized
		}
		out.Snapshots = append(out.Snapshots, snapshot)
	}
	slices.SortFunc(out.Snapshots, func(a, b *v1.HostingSnapshot) int {
		return cmp.Or(b.CreatedAt.AsTime().Compare(a.CreatedAt.AsTime()), cmp.Compare(a.Id, b.Id))
	})
	return connect.NewResponse(out), nil
}

// DownloadHostingSnapshot issues a short-lived GET for one archive on the owner's world.
func (s *Service) DownloadHostingSnapshot(ctx context.Context, req *connect.Request[v1.DownloadHostingSnapshotRequest]) (*connect.Response[v1.DownloadHostingSnapshotResponse], error) {
	_, storage, err := s.ownerStorage(ctx, req.Msg.Id, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	_, key, err := storage.resolveSnapshot(ctx, req.Msg.SnapshotId)
	if err != nil {
		return nil, hostingStorageError(err)
	}
	link, err := storage.download(ctx, key)
	if err != nil {
		return nil, hostingStorageError(err)
	}
	return connect.NewResponse(&v1.DownloadHostingSnapshotResponse{Url: link, ExpiresAt: timestamppb.New(s.now().Add(hostingLinkTTL))}), nil
}

// ChangeHostingSnapshot creates or deletes a restore point or schedules a restore.
func (s *Service) ChangeHostingSnapshot(ctx context.Context, req *connect.Request[v1.ChangeHostingSnapshotRequest]) (*connect.Response[v1.ChangeHostingSnapshotResponse], error) {
	msg := req.Msg
	a, storage, err := s.ownerStorage(ctx, msg.Id, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	job := hostingJob{ID: uuid.NewString()}
	switch msg.Action {
	case v1.HostingSnapshotAction_HOSTING_SNAPSHOT_ACTION_DELETE_POINT:
		if !validHostingID(msg.SnapshotId) {
			return nil, invalid("only manual restore points can be removed")
		}
		if a.state.Job.pending() {
			return nil, rpcError(connect.CodeFailedPrecondition, "another world operation is in progress")
		}
		err := storage.deleteObject(ctx, storage.prefix+"points/"+msg.SnapshotId+".json")
		if err != nil {
			return nil, hostingStorageError(err)
		}
		return connect.NewResponse(&v1.ChangeHostingSnapshotResponse{}), nil
	case v1.HostingSnapshotAction_HOSTING_SNAPSHOT_ACTION_CREATE_POINT:
		job.Kind = "point"
		points, err := storage.objects(ctx, "points/")
		if err != nil {
			return nil, hostingStorageError(err)
		}
		if countManualPoints(points) >= int(a.limits.RestorePoints) {
			return nil, rpcError(connect.CodeResourceExhausted, "the owner's plan has no available manual restore-point slots")
		}
	case v1.HostingSnapshotAction_HOSTING_SNAPSHOT_ACTION_RESTORE:
		job.Kind = "restore"
		m, _, err := storage.resolveSnapshot(ctx, msg.SnapshotId)
		if err != nil {
			return nil, hostingStorageError(err)
		}
		if m.Key == "" || m.Uninitialized {
			return nil, rpcError(connect.CodeFailedPrecondition, "the snapshot has no restorable world with verified integrity metadata")
		}
		job.Activation = &v1.HostingActivation{JobId: job.ID, Snapshot: m.ref()}
	default:
		return nil, invalid("unknown snapshot action")
	}
	result, err := s.queueHostingJob(ctx, msg.Id, msg.ActorUuid, job)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.ChangeHostingSnapshotResponse{Job: result}), nil
}

// BeginHostingUpload signs a PUT for a new key and the declared, plan-limited file length.
func (s *Service) BeginHostingUpload(ctx context.Context, req *connect.Request[v1.BeginHostingUploadRequest]) (*connect.Response[v1.BeginHostingUploadResponse], error) {
	msg := req.Msg
	a, storage, err := s.ownerStorage(ctx, msg.Id, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	if msg.SizeBytes <= 0 || msg.SizeBytes > a.limits.UploadBytes {
		return nil, rpcError(connect.CodeResourceExhausted, "the world ZIP exceeds the owner's upload limit")
	}
	id := uuid.NewString()
	link, err := storage.upload(ctx, storage.prefix+"uploads/"+id+".zip", msg.SizeBytes)
	if err != nil {
		return nil, hostingStorageError(err)
	}
	err = s.store.Write(ctx, func(tx transaction) error {
		a, err := s.hostingAccess(ctx, tx, msg.Id, msg.ActorUuid, true)
		if err != nil {
			return err
		}
		if msg.SizeBytes <= 0 || msg.SizeBytes > a.limits.UploadBytes {
			return rpcError(connect.CodeResourceExhausted, "the world ZIP exceeds the owner's upload limit")
		}
		if a.state.Job.pending() || a.state.Upload != nil {
			return rpcError(connect.CodeFailedPrecondition, "another world operation or upload is in progress")
		}
		a.state.Upload = &hostingUpload{ID: id, Bytes: msg.SizeBytes, Expires: s.now().Add(hostingUploadTTL)}
		return saveHosting(tx, msg.Id, a.state)
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.BeginHostingUploadResponse{UploadId: id, Url: link, ExpiresAt: timestamppb.New(s.now().Add(hostingLinkTTL))}), nil
}

// ImportHostingUpload freezes the uploaded object's identity and schedules offline validation.
func (s *Service) ImportHostingUpload(ctx context.Context, req *connect.Request[v1.ImportHostingUploadRequest]) (*connect.Response[v1.ImportHostingUploadResponse], error) {
	msg := req.Msg
	a, storage, err := s.ownerStorage(ctx, msg.Id, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	upload := a.state.Upload
	if upload == nil || upload.ID != msg.UploadId || !upload.Expires.After(s.now()) {
		return nil, rpcError(connect.CodeFailedPrecondition, "the upload lease expired")
	}
	key := storage.prefix + "uploads/" + upload.ID + ".zip"
	etag, err := storage.uploadETag(ctx, key, upload.Bytes)
	if err != nil {
		return nil, hostingStorageError(err)
	}
	id := uuid.NewString()
	job, err := s.queueHostingJob(ctx, msg.Id, msg.ActorUuid, hostingJob{
		ID: id, Kind: "import", Activation: &v1.HostingActivation{
			JobId: id, UploadKey: key, UploadEtag: etag, UploadBytes: upload.Bytes,
		},
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.ImportHostingUploadResponse{Job: job}), nil
}

func (s *Service) queueHostingJob(ctx context.Context, id, actor string, job hostingJob) (*v1.HostingJob, error) {
	err := s.store.Write(ctx, func(tx transaction) error {
		a, err := s.hostingAccess(ctx, tx, id, actor, true)
		if err != nil {
			return err
		}
		if a.state.Job.pending() {
			return rpcError(connect.CodeFailedPrecondition, "another world operation is in progress")
		}
		phase := a.server.Server.Phase
		recovering := job.Kind == "restore" && phase == v1.ServerPhase_SERVER_PHASE_FAILED
		if a.server.OverQuota || phase != hibernated && phase != v1.ServerPhase_SERVER_PHASE_READY && !recovering {
			return rpcError(connect.CodeFailedPrecondition, "the world is unavailable for this operation")
		}
		if job.Kind == "import" {
			upload := a.state.Upload
			if upload == nil || !upload.Expires.After(s.now()) || job.Activation.UploadKey != a.server.SnapshotPrefix+"uploads/"+upload.ID+".zip" ||
				upload.Bytes != job.Activation.UploadBytes || upload.Bytes > a.limits.UploadBytes {
				return rpcError(connect.CodeFailedPrecondition, "the world upload is no longer covered by its reservation or plan")
			}
		}
		job.Requested, job.Phase = s.now(), hostingStopping
		job.Resume = job.Kind != "point" || a.server.Server.Phase != hibernated
		a.state.Job = &job
		if err := saveHosting(tx, id, a.state); err != nil {
			return err
		}
		a.server.WakeRequestedAt = time.Time{}
		if err := saveServer(tx, a.server); err != nil {
			return err
		}
		return stageOperation(tx, id, func(op *serverOperation) { op.Desired = api.DesiredHibernated })
	})
	if err != nil {
		return nil, err
	}
	s.hostCache.invalidate(id)
	s.tryApply(ctx, id)
	return job.public(), nil
}

func (s *Service) advanceHosting(ctx context.Context) error {
	var jobs []record[hostingState]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		jobs, err = scan[hostingState](tx, hostingStates, "pending")
		return err
	}); err != nil {
		return err
	}
	group, ctx := errgroup.WithContext(ctx)
	group.SetLimit(4)
	for _, item := range jobs {
		group.Go(func() error {
			attempt, cancel := context.WithTimeout(ctx, 15*time.Second)
			defer cancel()
			if err := s.reconcileHosting(attempt, item.id, item.value); err != nil && !errors.Is(err, context.Canceled) {
				s.log.WarnContext(ctx, "world hosting operation will retry", "server_id", item.id)
			}
			return nil
		})
	}
	return group.Wait()
}

func (s *Service) reconcileHosting(ctx context.Context, id string, state hostingState) error {
	var record serverRecord
	var points int32
	err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		record, err = readServer(tx, id)
		if err != nil {
			return err
		}
		_, limits, err := s.worldHostingLimits(ctx, tx, record.Server.OwnerUuid)
		if err != nil {
			return err
		}
		points = limits.RestorePoints
		return nil
	})
	if err != nil || record.Deleting {
		return err
	}
	if !state.Job.pending() {
		if state.Upload == nil || s.now().Before(state.Upload.Expires) {
			return nil
		}
		storage, err := s.hostingStorage(ctx, record)
		if err != nil {
			return err
		}
		if err := storage.deleteObject(ctx, storage.prefix+"uploads/"+state.Upload.ID+".zip"); err != nil {
			return err
		}
		return s.store.Write(ctx, func(tx transaction) error {
			current, found, err := get[hostingState](tx, hostingStates, id)
			if err != nil || !found || current.Upload == nil || current.Upload.ID != state.Upload.ID || current.Job.pending() {
				return err
			}
			current.Upload = nil
			return saveHosting(tx, id, current)
		})
	}
	job := state.Job
	if job.Phase != hostingStarting && s.now().Sub(job.Requested) > hostingJobTTL {
		return s.stepHosting(ctx, id, job, hostingFailed, "The stop or storage operation timed out.", false)
	}
	var cr api.MinecraftServer
	if err := s.kube.Get(ctx, client.ObjectKey{Namespace: s.config.Namespace, Name: id}, &cr); err != nil {
		if kerrors.IsNotFound(err) {
			return nil
		}
		return err
	}
	if !isHostedWorld(&cr) || string(cr.UID) != record.KubeUID || !cr.DeletionTimestamp.IsZero() {
		return nil
	}
	switch job.Phase {
	case hostingStopping:
		if cr.Spec.Lifecycle.DesiredState == api.DesiredHibernated && cr.Status.Phase == api.PhaseHibernated && retirementConfirmed(&cr) {
			return s.stepHosting(ctx, id, job, hostingPreparing, "", false)
		}
	case hostingPreparing:
		if cr.Spec.Lifecycle.DesiredState != api.DesiredHibernated || cr.Status.Phase != api.PhaseHibernated || !retirementConfirmed(&cr) {
			return nil
		}
		storage, err := s.hostingStorage(ctx, record)
		if err != nil {
			return err
		}
		return s.prepareHostingJob(ctx, id, job, storage, points, cr.Status.LastSnapshot)
	case hostingStarting:
		if s.now().Sub(job.Requested) > hostingJobTTL && cr.Status.Phase == api.PhaseFailed && cr.Status.ObservedGeneration == cr.Generation {
			return s.stepHosting(ctx, id, job, hostingFailed, "The replacement runtime could not start. The previous world is available as a rollback point.", false)
		}
		if cr.Spec.Lifecycle.DesiredState == api.DesiredHibernated && retirementConfirmed(&cr) && record.OverQuota {
			return s.stepHosting(ctx, id, job, hostingFailed, "The owner's plan paused this world.", false)
		}
		if (job.AgentDone || job.Activation == nil) && cr.Spec.Lifecycle.DesiredState == api.DesiredRunning &&
			cr.Status.Phase == api.PhaseReady && cr.Status.ObservedGeneration == cr.Generation {
			return s.stepHosting(ctx, id, job, hostingComplete, job.Error, false)
		}
	}
	return nil
}

func (s *Service) prepareHostingJob(ctx context.Context, id string, job *hostingJob, storage hostingStorage, points int32, retired *api.SnapshotRef) error {
	latest, err := storage.manifest(ctx, storage.prefix+"latest.json")
	if err != nil && !storageMissing(err) {
		return err
	}
	if retired != nil && (latest.Key != retired.Key || latest.Size != retired.SizeBytes || latest.SHA256 != retired.SHA256) {
		return errors.New("snapshot storage has not returned the confirmed retirement receipt")
	}
	failure := ""
	if job.Kind == "point" {
		objects, err := storage.objects(ctx, "points/")
		if err != nil {
			return err
		}
		name := job.ID + ".json"
		switch {
		case slices.Contains(objects, name):
			// The first attempt committed the point and lost its reply.
		case countManualPoints(objects) >= int(points):
			failure = "The owner's plan has no available manual restore-point slots."
		case latest.Key == "" || latest.Uninitialized:
			failure = "The world does not have an initialized snapshot."
		default:
			if err := storage.writePoint(ctx, job.ID, latest); err != nil {
				return err
			}
		}
	} else {
		target := job.Activation.GetSnapshot().GetKey()
		if target != "" {
			if _, err := storage.s3.HeadObject(ctx, &s3.HeadObjectInput{Bucket: &storage.bucket, Key: &target}); err != nil {
				if !storageMissing(err) {
					return err
				}
				failure = "The requested snapshot expired. The previous world is being started."
			}
		}
		if failure == "" && latest.Key != "" && !latest.Uninitialized {
			if err := storage.writePoint(ctx, "rollback", latest); err != nil {
				return err
			}
		}
	}
	if job.Resume {
		return s.stepHosting(ctx, id, job, hostingStarting, failure, true)
	}
	return s.stepHosting(ctx, id, job, hostingComplete, failure, false)
}

func (s *Service) stepHosting(ctx context.Context, id string, job *hostingJob, phase v1.HostingJobPhase, reason string, start bool) error {
	var apply bool
	err := s.store.Write(ctx, func(tx transaction) error {
		record, err := readServer(tx, id)
		if err != nil || record.Deleting {
			return err
		}
		state, _, err := get[hostingState](tx, hostingStates, id)
		if err != nil || state.Job == nil || state.Job.ID != job.ID || state.Job.Phase != job.Phase {
			return err
		}
		if start {
			over, err := s.overQuota(ctx, tx, &record)
			if err != nil {
				return err
			}
			if over {
				phase, reason = hostingFailed, "The owner's plan paused this world."
			} else {
				apply = true
				if err := stageOperation(tx, id, func(op *serverOperation) { op.Desired = api.DesiredRunning }); err != nil {
					return err
				}
			}
		}
		if phase == hostingStarting {
			state.Job.Requested = s.now()
		}
		state.Job.Phase, state.Job.Error = phase, reason
		if phase == hostingComplete && reason != "" {
			state.Job.Phase = hostingFailed
		}
		if phase == hostingStarting && reason != "" {
			state.Job.Activation = nil
		}
		return saveHosting(tx, id, state)
	})
	if err == nil && apply {
		s.tryApply(ctx, id)
	}
	return err
}

func countManualPoints(objects []string) int {
	count := 0
	for _, file := range objects {
		if id, ok := strings.CutSuffix(file, ".json"); ok && validHostingID(id) {
			count++
		}
	}
	return count
}
