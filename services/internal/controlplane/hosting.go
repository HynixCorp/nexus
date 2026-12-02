package controlplane

import (
	"context"
	"errors"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/nats-io/nats.go"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	hostingStates table = "hosting_state"
	hostingAudit  table = "hosting_console_audit"
)

type hostingService struct {
	config   HostingConfig
	publicS3 string
	broker   *nats.Conn
}

type hostingState struct {
	PluginErrors map[string]string
	Desired      map[string]string
	Active       map[string]string
	Job          *hostingJob
	Upload       *hostingUpload
	Commands     []time.Time
}

type hostingJob struct {
	ID, Kind, Error string
	Phase           v1.HostingJobPhase
	Resume          bool
	Activation      *v1.HostingActivation
	// AgentDone records a durably committed activation before the runtime
	// opens admission. The worker waits independently for Ready.
	AgentDone bool
	Requested time.Time
}

func (j *hostingJob) public() *v1.HostingJob {
	if j == nil {
		return nil
	}
	return &v1.HostingJob{Id: j.ID, Phase: j.Phase, Error: j.Error}
}

func (j *hostingJob) pending() bool {
	return j != nil && j.Phase != v1.HostingJobPhase_HOSTING_JOB_PHASE_COMPLETE && j.Phase != v1.HostingJobPhase_HOSTING_JOB_PHASE_FAILED
}

type hostingUpload struct {
	ID      string
	Bytes   int64
	Expires time.Time
}

func saveHosting(tx transaction, id string, state hostingState) error {
	group := ""
	if state.Job.pending() || state.Upload != nil {
		group = "pending"
	}
	return put(tx, hostingStates, id, group, state)
}

// UseHosting enables hosted-world operations for clusters with scoped broker
// identities and per-world snapshot credentials.
func (s *Service) UseHosting(cfg HostingConfig, publicS3 string, broker *nats.Conn) error {
	if broker == nil || s.unboundWorkloadTokens || s.credentials == nil || s.credentials.nats == nil || s.credentials.snapshots == nil {
		return errors.New("hosting requires Kubernetes, per-server NATS and scoped snapshot credentials")
	}
	if _, shared := s.credentials.snapshots.(SharedSnapshotIssuer); shared {
		return errors.New("hosting requires per-world snapshot credentials")
	}
	if publicS3 != "" && !publicHostingURL(publicS3) {
		return errors.New("NEXUS_HOSTING_PUBLIC_S3 must be an HTTPS origin")
	}
	s.hosting = &hostingService{config: cfg, publicS3: publicS3, broker: broker}
	return nil
}

type hostingAccess struct {
	server serverRecord
	state  hostingState
	player string
	owner  bool
	plan   planRecord
	limits *v1.HostingLimits
}

func (s *Service) hostingAccess(ctx context.Context, tx transaction, id, player string, ownerOnly bool) (hostingAccess, error) {
	var a hostingAccess
	if s.hosting == nil {
		return a, rpcError(connect.CodeUnimplemented, "hosting tools are disabled")
	}
	if !validLabel(id) {
		return a, invalid("invalid server identifier")
	}
	claims := identity(ctx)
	if claims.Role == "player" {
		player, _ = strings.CutPrefix(claims.Subject, "player:")
	}
	switch {
	case claims.Role == "player", claims.Role == "admin":
	case claims.Role == "lobby" && claims.ServerUID != "" && s.PlayerOnWorkload(claims, player):
	case scopedPersistent(claims) && claims.Subject == "server:"+id && s.PlayerOnWorkload(claims, player):
	default:
		return a, rpcError(connect.CodePermissionDenied, "world management permission is required")
	}
	record, err := readServer(tx, id)
	if err != nil {
		return a, err
	}
	server, err := hydrateServer(tx, record)
	if err != nil {
		return a, err
	}
	if player == "" ||
		!record.Managed || record.Deleting || slices.Contains(server.GetTags(), "official-realm") || server.Kind != v1.ServerKind_SERVER_KIND_PERSISTENT ||
		record.SnapshotPrefix != snapshotPrefix(id) ||
		(server.OwnerUuid != player && (ownerOnly || !isPersistentAdmin(server, player))) {
		return a, rpcError(connect.CodePermissionDenied, "world management permission is required")
	}
	a.server, a.player, a.owner = record, player, server.OwnerUuid == player
	a.state, _, err = get[hostingState](tx, hostingStates, id)
	if err != nil {
		return a, err
	}
	a.plan, a.limits, err = s.worldHostingLimits(ctx, tx, server.OwnerUuid)
	if a.limits != nil && server.GetTemplateId() != "survival-vanilla" {
		a.limits.UploadBytes = 0
	}
	return a, err
}

func (s *Service) worldHostingLimits(ctx context.Context, tx transaction, owner string) (planRecord, *v1.HostingLimits, error) {
	id, plan, err := playerPlan(tx, owner)
	if err != nil {
		return plan, nil, err
	}
	supporter := ""
	if s.supporters != nil {
		if pg, ok := tx.(postgresTx); ok {
			ctx = economy.WithBillingTransaction(ctx, pg.tx)
		}
		grants, err := s.supporters.read(ctx, []string{owner}, s.now())
		if err != nil {
			return plan, nil, err
		}
		supporter = grants[owner].GetSupporter().GetRankId()
	}
	return plan, s.hosting.config.limits(id, supporter), nil
}

func (s *Service) hostingRead(ctx context.Context, id, actor string, ownerOnly bool) (a hostingAccess, err error) {
	err = s.store.Read(ctx, func(tx transaction) error {
		var err error
		a, err = s.hostingAccess(ctx, tx, id, actor, ownerOnly)
		return err
	})
	return
}

func (s *Service) hostingCatalog(tx transaction, a hostingAccess) ([]*v1.HostedPlugin, error) {
	var result []*v1.HostedPlugin
	listed := make(map[string]bool)
	for _, plugin := range s.hosting.config.Plugins {
		minimum, err := namedPlan(tx, plugin.MinimumPlan)
		if err != nil {
			return nil, err
		}
		entry := &v1.HostedPlugin{
			Id: plugin.ID, Name: plugin.Name, MinimumPlan: plugin.MinimumPlan, Compatibility: plugin.Compatibility,
			DesiredVersion: a.state.Desired[plugin.ID], ActiveVersion: a.state.Active[plugin.ID], Error: a.state.PluginErrors[plugin.ID],
			Available: a.plan.Rank >= minimum.Rank && slices.Contains(plugin.Templates, a.server.Server.GetTemplateId()),
		}
		for _, release := range plugin.Releases {
			entry.Releases = append(entry.Releases, &v1.HostedPluginRelease{
				Version: release.Version, SourceUrl: release.URL, Sha256: release.SHA256,
			})
		}
		result = append(result, entry)
		listed[entry.Id] = true
	}
	var retired []string
	for id := range a.state.Desired {
		if !listed[id] {
			retired = append(retired, id)
		}
	}
	slices.Sort(retired)
	for _, id := range retired {
		result = append(result, &v1.HostedPlugin{
			Id: id, Name: id, DesiredVersion: a.state.Desired[id], ActiveVersion: a.state.Active[id],
			Compatibility: "This plugin was withdrawn from the marketplace.",
		})
	}
	return result, nil
}

// GetHosting returns current limits, pending changes and tools for a managed world.
func (s *Service) GetHosting(ctx context.Context, req *connect.Request[v1.GetHostingRequest]) (*connect.Response[v1.GetHostingResponse], error) {
	msg := req.Msg
	out := new(v1.GetHostingResponse)
	err := s.store.Read(ctx, func(tx transaction) error {
		a, err := s.hostingAccess(ctx, tx, msg.Id, msg.ActorUuid, false)
		if err != nil {
			return err
		}
		out.Owner, out.Name, out.Limits = a.owner, a.server.Server.GetDisplayName(), a.limits
		out.ConsoleOnline = a.limits.Console && !a.state.Job.pending() && a.server.Server.Phase == v1.ServerPhase_SERVER_PHASE_READY
		for _, verb := range s.hosting.config.Console.Allow {
			if !slices.Contains(s.hosting.config.Console.Deny, verb) {
				out.ConsoleCommands = append(out.ConsoleCommands, verb)
			}
		}
		if a.owner {
			out.Job = a.state.Job.public()
			out.Plugins, err = s.hostingCatalog(tx, a)
		}
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(out), nil
}

// SetHostedPlugin records an owner's catalog selection for the next agent boot.
func (s *Service) SetHostedPlugin(ctx context.Context, req *connect.Request[v1.SetHostedPluginRequest]) (*connect.Response[v1.SetHostedPluginResponse], error) {
	msg := req.Msg
	err := s.store.Write(ctx, func(tx transaction) error {
		a, err := s.hostingAccess(ctx, tx, msg.Id, msg.ActorUuid, true)
		if err != nil {
			return err
		}
		if !hostingOwnerToolsAllowed(identity(ctx)) {
			return rpcError(connect.CodePermissionDenied, "use the dashboard to change installed plugins")
		}
		if msg.Version == "" {
			delete(a.state.Desired, msg.PluginId)
			return saveHosting(tx, msg.Id, a.state)
		}
		catalog, err := s.hostingCatalog(tx, a)
		if err != nil {
			return err
		}
		for _, entry := range catalog {
			if entry.Id != msg.PluginId || !entry.Available {
				continue
			}
			if !slices.ContainsFunc(entry.Releases, func(release *v1.HostedPluginRelease) bool { return release.Version == msg.Version }) {
				break
			}
			if len(a.state.Desired) > int(a.limits.PluginSlots) || (entry.DesiredVersion == "" && len(a.state.Desired) >= int(a.limits.PluginSlots)) {
				return rpcError(connect.CodeResourceExhausted, "the owner's plan has no available plugin slots")
			}
			if a.state.Desired == nil {
				a.state.Desired = make(map[string]string)
			}
			a.state.Desired[entry.Id] = msg.Version
			return saveHosting(tx, msg.Id, a.state)
		}
		return rpcError(connect.CodeFailedPrecondition, "the selected release is unavailable for this world")
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.SetHostedPluginResponse{}), nil
}

func (s *Service) hostingPod(ctx context.Context, id, uid string) (*core.Pod, error) {
	var pod core.Pod
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: id}
	if err := s.kube.Get(ctx, key, &pod); err != nil || pod.UID == "" || !pod.DeletionTimestamp.IsZero() {
		return nil, rpcError(connect.CodeUnavailable, "the world runtime is unavailable")
	}
	owner := metav1.GetControllerOf(&pod)
	if uid == "" || owner == nil || string(owner.UID) != uid || owner.Kind != "MinecraftServer" || owner.Name != id {
		return nil, rpcError(connect.CodeUnavailable, "the world runtime is unavailable")
	}
	return &pod, nil
}

func (s *Service) hostingBootIdentity(ctx context.Context, id, podUID string) error {
	if s.hosting == nil {
		return rpcError(connect.CodeUnimplemented, "hosting tools are disabled")
	}
	claims := identity(ctx)
	if !scopedPersistent(claims) || claims.Subject != "server:"+id || podUID == "" {
		return rpcError(connect.CodePermissionDenied, "current world runtime required")
	}
	// Read the pod directly rather than using a cached status projection:
	// agent startup can precede the operator's first phase update.
	pod, err := s.hostingPod(ctx, id, claims.ServerUID)
	if err != nil {
		return err
	}
	if string(pod.UID) != podUID {
		return rpcError(connect.CodePermissionDenied, "current world runtime required")
	}
	return nil
}

// GetHostingBoot returns the current approved plugin set and any activation
// assigned to the current runtime.
func (s *Service) GetHostingBoot(ctx context.Context, req *connect.Request[v1.GetHostingBootRequest]) (*connect.Response[v1.GetHostingBootResponse], error) {
	msg := req.Msg
	if err := s.hostingBootIdentity(ctx, msg.Id, msg.PodUid); err != nil {
		return nil, err
	}
	out := new(v1.GetHostingBootResponse)
	err := s.store.Read(ctx, func(tx transaction) error {
		record, err := readServer(tx, msg.Id)
		if err != nil {
			return err
		}
		if !record.Managed || record.Deleting || slices.Contains(record.Server.GetTags(), "official-realm") ||
			record.KubeUID != identity(ctx).ServerUID ||
			record.Server.GetKind() != v1.ServerKind_SERVER_KIND_PERSISTENT || record.SnapshotPrefix != snapshotPrefix(msg.Id) {
			return rpcError(connect.CodePermissionDenied, "current managed world required")
		}
		state, _, err := get[hostingState](tx, hostingStates, msg.Id)
		if err != nil {
			return err
		}
		if state.Job.pending() && state.Job.Phase == v1.HostingJobPhase_HOSTING_JOB_PHASE_STARTING && !state.Job.AgentDone {
			out.Activation = state.Job.Activation
		}
		plan, limits, err := s.worldHostingLimits(ctx, tx, record.Server.OwnerUuid)
		if err != nil {
			return err
		}
		catalog, err := s.hostingCatalog(tx, hostingAccess{server: record, state: state, plan: plan})
		if err != nil {
			return err
		}
		for _, plugin := range catalog {
			for _, release := range plugin.Releases {
				if plugin.Available && release.Version == plugin.DesiredVersion && len(out.Plugins) < int(limits.PluginSlots) {
					out.Plugins = append(out.Plugins, &v1.HostingPluginInstall{Id: plugin.Id, Release: release})
				}
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(out), nil
}

// ReportHostingBoot records installed versions and an activation outcome.
func (s *Service) ReportHostingBoot(ctx context.Context, req *connect.Request[v1.ReportHostingBootRequest]) (*connect.Response[v1.ReportHostingBootResponse], error) {
	msg := req.Msg
	if err := s.hostingBootIdentity(ctx, msg.Id, msg.PodUid); err != nil {
		return nil, err
	}
	if len(msg.Plugins) > 32 || len(msg.PluginErrors) > 32 {
		return nil, invalid("too many plugin versions")
	}
	for id, version := range msg.Plugins {
		if !validLabel(id) || len(version) > 80 {
			return nil, invalid("invalid plugin version report")
		}
	}
	err := s.store.Write(ctx, func(tx transaction) error {
		record, err := readServer(tx, msg.Id)
		if err != nil {
			return err
		}
		if record.KubeUID != identity(ctx).ServerUID || record.Deleting {
			return rpcError(connect.CodePermissionDenied, "current world runtime required")
		}
		state, _, err := get[hostingState](tx, hostingStates, msg.Id)
		if err != nil {
			return err
		}
		state.Active = msg.Plugins
		state.PluginErrors = make(map[string]string, len(msg.PluginErrors))
		for id := range msg.PluginErrors {
			if validLabel(id) {
				state.PluginErrors[id] = "The release could not be downloaded and verified. No jar was installed."
			}
		}
		if job := state.Job; job.pending() && job.ID == msg.JobId && job.Phase == v1.HostingJobPhase_HOSTING_JOB_PHASE_STARTING {
			job.AgentDone = true
			if msg.ActivationFailed {
				if job.Kind == "import" {
					job.Error = "The world ZIP failed validation or changed after submission. The previous world is being started."
				} else {
					job.Error = "The snapshot failed verification. The previous world is being started."
				}
			}
		}
		return saveHosting(tx, msg.Id, state)
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.ReportHostingBootResponse{}), nil
}

func (s *Service) hostingBusy(tx transaction, id string) (bool, error) {
	if s.hosting == nil {
		return false, nil
	}
	state, _, err := get[hostingState](tx, hostingStates, id)
	return state.Job.pending(), err
}

func isHostedWorld(cr *api.MinecraftServer) bool {
	return cr != nil && cr.Spec.Kind == api.KindPersistent && cr.Spec.OwnerUUID != "" && cr.Annotations[managedAnnotation] == "true" && cr.Annotations["nexus.jcedeno.us/official-realm"] == ""
}
