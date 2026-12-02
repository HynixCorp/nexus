package controlplane

import (
	"context"
	"encoding/json"
	"fmt"
	"maps"
	"strconv"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/resourceversion"
	"k8s.io/client-go/tools/cache"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	lifecycleSubject    = "nexus.server.lifecycle"
	snapshotSubject     = "nexus.server.snapshot.delete"
	managedAnnotation   = "nexus.jcedeno.us/controlplane-managed"
	operationAnnotation = "nexus.jcedeno.us/controlplane-operation"
)

type serverOperation struct {
	Revision    string
	Create      *api.MinecraftServerSpec `json:",omitempty"`
	Desired     api.DesiredState         `json:",omitempty"`
	DisplayName *string                  `json:",omitempty"`
	Settings    *map[string]string       `json:",omitempty"`
	Official    *officialRuntime         `json:",omitempty"`
	Delete      bool                     `json:",omitempty"`
}

type officialRuntime struct {
	MemoryMB           int32
	IdleTimeoutSeconds int32
}

func officialResourceMatches(record serverRecord, cr *api.MinecraftServer) bool {
	return cr.Annotations[managedAnnotation] == "true" &&
		cr.Annotations[workload.OfficialRealmAnnotation] == record.OfficialKey &&
		(record.KubeUID == "" || record.KubeUID == string(cr.UID))
}

func stageOperation(tx transaction, id string, mutate func(*serverOperation)) error {
	op, _, err := get[serverOperation](tx, operations, id)
	if err != nil {
		return err
	}
	op.Revision = uuid.NewString()
	mutate(&op)
	return put(tx, operations, id, "", op)
}

func (s *Service) tryApply(ctx context.Context, id string) {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if err := s.applyOperation(ctx, id); err != nil && ctx.Err() == nil {
		s.log.WarnContext(ctx, "MinecraftServer change queued for retry", "server_id", id, "error", err)
	}
}

func (s *Service) applyOperation(ctx context.Context, id string) error {
	// Serialize writes per server within this process so two RPCs cannot apply
	// Kubernetes changes in reverse commit order. The worker uses the same lock.
	lock := &s.operationLocks[operationShard(id)]
	select {
	case <-ctx.Done():
		return ctx.Err()
	case *lock <- struct{}{}:
	}
	defer func() { <-*lock }()

	// Read Kubernetes before the operation. If a replica applies a newer
	// operation after this GET, the resource-version precondition rejects our write.
	key := types.NamespacedName{Namespace: s.config.Namespace, Name: id}
	var current api.MinecraftServer
	err := s.kube.Get(ctx, key, &current)
	if err != nil && !kerrors.IsNotFound(err) {
		return err
	}
	exists := err == nil

	var op serverOperation
	var stored serverRecord
	var found bool
	err = s.store.Read(ctx, func(tx transaction) error {
		var err error
		op, found, err = get[serverOperation](tx, operations, id)
		if err != nil || !found {
			return err
		}
		stored, _, err = get[serverRecord](tx, servers, id)
		return err
	})
	if err != nil || !found || stored.Server == nil {
		return err
	}
	if exists && (stored.KubeUID != "" && stored.KubeUID != string(current.UID) ||
		stored.Managed && current.Annotations[managedAnnotation] != "true" ||
		stored.OfficialKey != "" && !officialResourceMatches(stored, &current)) {
		if op.Delete {
			// That name now belongs to another object. Our instance is already gone.
			return s.finalizeServerRemoval(ctx, id, stored.KubeUID, !usesSnapshotPrefix(&current, id))
		}
		return fmt.Errorf("MinecraftServer %s is owned by another resource", id)
	}

	switch {
	case op.Delete:
		if !exists {
			if err := s.kube.Get(ctx, key, &current); !kerrors.IsNotFound(err) {
				return err
			}
			return s.finalizeDelete(ctx, id, stored.KubeUID)
		}
		if current.DeletionTimestamp.IsZero() {
			if !retirementConfirmed(&current) {
				if current.Spec.Lifecycle.DesiredState == api.DesiredTerminated {
					return nil
				}
				before := current.DeepCopy()
				current.Spec.Lifecycle.DesiredState = api.DesiredTerminated
				return s.kube.Patch(ctx, &current, client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{}))
			}
			// The runtime is confirmed gone: release the owner's quota even if
			// finalizers keep the object around for a while.
			if err := s.markRetired(ctx, id); err != nil {
				return err
			}
			propagation := metav1.DeletePropagationForeground
			uid, version := current.UID, current.ResourceVersion
			err = s.kube.Delete(ctx, &current, client.PropagationPolicy(propagation),
				client.Preconditions{UID: &uid, ResourceVersion: &version})
			if err != nil && !kerrors.IsNotFound(err) {
				return err
			}
			if err := s.kube.Get(ctx, key, &current); kerrors.IsNotFound(err) {
				return s.finalizeDelete(ctx, id, stored.KubeUID)
			} else if err != nil {
				return err
			}
		}
		return nil
	case !exists:
		if op.Create == nil {
			if err := s.kube.Get(ctx, key, &current); !kerrors.IsNotFound(err) {
				return err // The remaining operation will be retried against the resource.
			}
			return s.finalizeDelete(ctx, id, stored.KubeUID)
		}
		current.ObjectMeta = metav1.ObjectMeta{
			Namespace: key.Namespace, Name: id,
			Labels: map[string]string{
				api.LabelServerID: id, api.LabelKind: string(op.Create.Kind), api.LabelGameType: op.Create.GameType,
			},
			Annotations: map[string]string{managedAnnotation: "true"},
		}
		if op.Create.OwnerUUID != "" {
			current.Labels[api.LabelOwner] = op.Create.OwnerUUID
		}
		current.Spec = *op.Create
		if stored.OfficialKey != "" {
			current.Annotations[workload.OfficialRealmAnnotation] = stored.OfficialKey
			if stored.OfficialLost && stored.SnapshotPrefix != "" {
				current.Annotations[workload.OfficialRecoveryAnnotation] = "true"
			}
		}
		applySpec(&current, op)
		if err := s.kube.Create(ctx, &current); err != nil {
			return err
		}
	case !current.DeletionTimestamp.IsZero():
		return nil
	case current.Annotations[operationAnnotation] != op.Revision:
		before := current.DeepCopy()
		applySpec(&current, op)
		if err := s.kube.Patch(ctx, &current, client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{})); err != nil {
			return err
		}
	}
	return s.store.Write(ctx, func(tx transaction) error {
		latest, _, err := get[serverOperation](tx, operations, id)
		if err != nil {
			return err
		}
		record, found, err := get[serverRecord](tx, servers, id)
		if err != nil || !found {
			return err
		}
		if record.KubeUID == "" && current.UID != "" {
			record.KubeUID = string(current.UID)
			record.OfficialLost = false
			if err := saveServer(tx, record); err != nil {
				return err
			}
		}
		if latest.Revision == op.Revision {
			return tx.remove(operations, id)
		}
		return nil
	})
}

// conditionRetirementConfirmed is the MinecraftServer status condition the
// operator sets once an uncached read found no pod and the stop is settled.
const conditionRetirementConfirmed = "RetirementConfirmed"

// retirementConfirmed reports whether the operator confirmed, for the current
// spec, that the server has no pod and will not get one until the spec changes.
// A lost pod whose final save could not be verified is not confirmed.
func retirementConfirmed(cr *api.MinecraftServer) bool {
	condition := meta.FindStatusCondition(cr.Status.Conditions, conditionRetirementConfirmed)
	return condition != nil && condition.Status == metav1.ConditionTrue &&
		condition.ObservedGeneration == cr.Generation &&
		(cr.Status.Phase == api.PhaseHibernated || cr.Status.Phase == api.PhaseTerminated)
}

func operationShard(id string) byte {
	var hash byte
	for i := 0; i < len(id); i++ {
		hash = 31*hash + id[i]
	}
	return hash % 64
}

func applySpec(cr *api.MinecraftServer, op serverOperation) {
	if cr.Annotations == nil {
		cr.Annotations = make(map[string]string)
	}
	cr.Annotations[operationAnnotation] = op.Revision
	if op.Desired != "" {
		cr.Spec.Lifecycle.DesiredState = op.Desired
	}
	if op.DisplayName != nil {
		cr.Spec.DisplayName = *op.DisplayName
	}
	if op.Settings != nil {
		cr.Spec.Settings = maps.Clone(*op.Settings)
	}
	if op.Official != nil {
		setOfficialMemory(&cr.Spec, op.Official.MemoryMB)
		cr.Spec.Lifecycle.IdleTimeoutSeconds = op.Official.IdleTimeoutSeconds
		cr.Spec.Lifecycle.IdleTimeoutSecondsSet = op.Official.IdleTimeoutSeconds == 0
		cr.Spec.Lifecycle.MaxLifetimeSeconds = 0
		cr.Spec.Lifecycle.MaxLifetimeSecondsSet = true
	}
}

func (s *Service) applyPending(ctx context.Context) error {
	var ops []row
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		ops, err = tx.scan(operations, "")
		return err
	}); err != nil {
		return err
	}
	group, ctx := errgroup.WithContext(ctx)
	group.SetLimit(8)
	for _, op := range ops {
		if ctx.Err() != nil {
			break
		}
		group.Go(func() error {
			s.tryApply(ctx, op.id)
			return nil
		})
	}
	return group.Wait()
}

type eventRecord struct {
	Subject string `json:"subject"`
	Payload []byte `json:"payload"`
}

func queueEvent(tx transaction, subject string, message proto.Message) error {
	payload, err := proto.Marshal(message)
	if err != nil {
		return err
	}
	return queuePayload(tx, subject, payload)
}

func queuePayload(tx transaction, subject string, payload []byte) error {
	id, err := uuid.NewV7()
	if err != nil {
		return err
	}
	return put(tx, outbox, id.String(), "", eventRecord{Subject: subject, Payload: payload})
}

func (s *Service) queueLifecycle(tx transaction, server *v1.Server, before v1.ServerPhase, change string) error {
	if len(server.PendingDomains) > 0 {
		// Broadcast subscribers route traffic; unverified claims are owner data.
		server = proto.CloneOf(server)
		server.PendingDomains = nil
	}
	return queueEvent(tx, lifecycleSubject, &v1.ServerLifecycleEvent{
		Server: server, PreviousPhase: before, At: timestamppb.New(s.now()), Change: change,
	})
}

func (s *Service) flushEvents(ctx context.Context) error {
	var events []record[eventRecord]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		events, err = scan[eventRecord](tx, outbox, "")
		return err
	}); err != nil {
		return err
	}
	for _, event := range events {
		if err := s.publishOutboxEvent(ctx, event.value); err != nil {
			return err
		}
		if err := s.store.Write(ctx, func(tx transaction) error { return tx.remove(outbox, event.id) }); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) publishOutboxEvent(ctx context.Context, event eventRecord) error {
	if strings.HasPrefix(event.Subject, sessionresult.Prefix) {
		bus, ok := s.bus.(sessionPublishBus)
		if !ok || s.credentials == nil {
			return fmt.Errorf("verified session publication is unavailable")
		}
		return bus.publishVerifiedSession(ctx, s.credentials.key, event.Subject, event.Payload)
	}
	return s.bus.Publish(ctx, event.Subject, event.Payload)
}

// markRetired records that a deleting server's runtime is confirmed gone, which
// stops charging the owner's quota for it.
func (s *Service) markRetired(ctx context.Context, id string) error {
	var changed []string
	err := s.store.Write(ctx, func(tx transaction) error {
		record, found, err := get[serverRecord](tx, servers, id)
		if err != nil || !found || !record.Deleting || record.Retired {
			return err
		}
		record.Retired = true
		if err := saveServer(tx, record); err != nil {
			return err
		}
		result, err := s.reconcileEntitlements(ctx, tx, record.Server.OwnerUuid)
		changed = result.changed
		return err
	})
	if err == nil {
		for _, server := range changed {
			s.hostCache.invalidate(server)
		}
	}
	return err
}

func (s *Service) finalizeDelete(ctx context.Context, id, uid string) error {
	var replacement api.MinecraftServer
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: id}
	err := s.kube.Get(ctx, key, &replacement)
	if err != nil && !kerrors.IsNotFound(err) {
		return err
	}
	if err == nil && uid != "" && uid == string(replacement.UID) && replacement.Annotations[workload.OfficialRealmAnnotation] != "" {
		return nil
	}
	return s.finalizeServerRemoval(ctx, id, uid,
		kerrors.IsNotFound(err) || !usesSnapshotPrefix(&replacement, id))
}

func usesSnapshotPrefix(cr *api.MinecraftServer, id string) bool {
	prefix := strings.TrimSuffix(cr.Spec.Persistence.SnapshotPrefix, "/")
	return prefix+"/" == snapshotPrefix(id) ||
		prefix == "" && cr.Spec.Persistence.Mode == api.PersistenceSnapshot
}

func (s *Service) finalizeServerRemoval(ctx context.Context, id, uid string, cleanupAllowed bool) error {
	var deleted bool
	var changed []string
	err := s.store.Write(ctx, func(tx transaction) error {
		record, found, err := get[serverRecord](tx, servers, id)
		if err != nil || !found {
			return err
		}
		if uid != "" && record.KubeUID != "" && uid != record.KubeUID {
			return nil
		}
		server, err := hydrateServer(tx, record)
		if err != nil {
			return err
		}
		previous := server.Phase
		if record.OfficialKey != "" && !record.Deleting {
			if record.OfficialLost {
				return nil
			}
			record.OfficialLost = true
			record.KubeUID, record.KubeVersion = "", ""
			record.WakeRequestedAt = time.Time{}
			record.Server.Address, record.Server.OnlinePlayers = nil, 0
			record.Server.Phase = v1.ServerPhase_SERVER_PHASE_FAILED
			server.Address, server.OnlinePlayers, server.Phase = nil, 0, record.Server.Phase
			if err := tx.remove(operations, id); err != nil {
				return err
			}
			if err := saveServer(tx, record); err != nil {
				return err
			}
			deleted = true // Invalidate routes to the lost workload.
			return s.queueLifecycle(tx, server, previous, "phase_changed")
		}
		server.Address, server.OnlinePlayers, server.Phase = nil, 0, terminated
		if err := s.queueLifecycle(tx, server, previous, "deleted"); err != nil {
			return err
		}
		// Only an explicit deletion discards a world. The cleanup row is the
		// durable request; the JetStream message remains as a notification.
		if cleanupAllowed && record.Deleting && record.SnapshotPrefix == snapshotPrefix(id) {
			if err := s.queueSnapshotCleanup(tx, record); err != nil {
				return err
			}
			payload, err := json.Marshal(map[string]string{"server_id": id, "snapshot_prefix": record.SnapshotPrefix})
			if err != nil {
				return err
			}
			if err := queuePayload(tx, snapshotSubject, payload); err != nil {
				return err
			}
		}
		for _, name := range []table{serverMembers, hostnames, wakeEvents} {
			rows, err := tx.scan(name, id)
			if err != nil {
				return err
			}
			for _, row := range rows {
				if err := tx.remove(name, row.id); err != nil {
					return err
				}
			}
		}
		if err := tx.remove(operations, id); err != nil {
			return err
		}
		if err := tx.remove(hostingStates, id); err != nil {
			return err
		}
		if err := tx.remove(servers, id); err != nil {
			return err
		}
		deleted = true
		// A freed slot or domain may bring another of the owner's servers back within the plan.
		result, err := s.reconcileEntitlements(ctx, tx, record.Server.OwnerUuid)
		changed = result.changed
		return err
	})
	if deleted && err == nil {
		s.hostCache.invalidate(id)
		for _, server := range changed {
			s.hostCache.invalidate(server)
		}
	}
	return err
}

// ServerEvents supplies informer callbacks for projecting MinecraftServer changes.
func (s *Service) ServerEvents(ctx context.Context) cache.ResourceEventHandler {
	return cache.ResourceEventHandlerFuncs{
		AddFunc: func(obj any) {
			if cr, ok := obj.(*api.MinecraftServer); ok && cr.Namespace == s.config.Namespace {
				s.enqueueCredentials(cr)
			}
			s.handleServerEvent(ctx, obj, false)
		},
		UpdateFunc: func(old, obj any) {
			cr, ok := obj.(*api.MinecraftServer)
			before, beforeOK := old.(*api.MinecraftServer)
			if ok && beforeOK && cr.Namespace == s.config.Namespace &&
				(cr.Generation != before.Generation || cr.UID != before.UID ||
					cr.Status.Phase != before.Status.Phase ||
					cr.Annotations[tokenGeneration] != before.Annotations[tokenGeneration] ||
					cr.DeletionTimestamp.IsZero() != before.DeletionTimestamp.IsZero()) {
				s.enqueueCredentials(cr)
			}
			s.handleServerEvent(ctx, obj, false)
		},
		DeleteFunc: func(obj any) { s.handleServerEvent(ctx, obj, true) },
	}
}

func (s *Service) handleServerEvent(ctx context.Context, obj any, deleted bool) {
	if tombstone, ok := obj.(cache.DeletedFinalStateUnknown); ok {
		obj = tombstone.Obj
	}
	cr, ok := obj.(*api.MinecraftServer)
	if !ok || cr.Namespace != s.config.Namespace {
		return
	}
	s.retryObservation(ctx, "MinecraftServer", cr.Name, func(attempt context.Context) error {
		if deleted {
			return s.finalizeDelete(attempt, cr.Name, string(cr.UID))
		}
		return s.observeServer(attempt, cr)
	})
}

func (s *Service) retryObservation(ctx context.Context, kind, id string, run func(context.Context) error) {
	for ctx.Err() == nil {
		attempt, cancel := context.WithTimeout(ctx, 5*time.Second)
		err := run(attempt)
		cancel()
		if err == nil {
			return
		}
		s.log.WarnContext(ctx, "retrying Kubernetes observation", "kind", kind, "id", id, "error", err)
		timer := time.NewTimer(time.Second)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
		}
	}
}

func (s *Service) observeServer(ctx context.Context, cr *api.MinecraftServer) error {
	changed := false
	var newHostname string
	var released []string
	err := s.store.Write(ctx, func(tx transaction) error {
		record, found, err := get[serverRecord](tx, servers, cr.Name)
		if err != nil {
			return err
		}
		if found && record.KubeUID != "" && record.KubeUID != string(cr.UID) ||
			found && record.OfficialKey != "" && !officialResourceMatches(record, cr) ||
			found && record.Server.Slug != "" && previouslyObserved(cr.ResourceVersion, record.KubeVersion) ||
			!found && cr.Annotations[managedAnnotation] == "true" {
			return nil
		}
		if !found {
			record.Server = &v1.Server{
				Id: cr.Name, CreatedAt: timestamppb.New(cr.CreationTimestamp.Time),
				Visibility: v1.Visibility_VISIBILITY_UNLISTED,
			}
			if cr.Spec.OwnerUUID == "" {
				record.Server.Visibility = v1.Visibility_VISIBILITY_PUBLIC
			}
		}
		server := record.Server
		if server.Slug == "" {
			slug, err := reserveSlug(tx, s.config.PlayDomain, "", cr.Name, newServerID())
			if err != nil {
				return err
			}
			server.Slug = slug
			newHostname = slug + "." + s.config.PlayDomain
		}
		if !record.Managed {
			if err := projectServerSpec(tx, server, cr); err != nil {
				return err
			}
			record.SnapshotPrefix = cr.Spec.Persistence.SnapshotPrefix
		}
		record.KubeUID, record.KubeVersion = string(cr.UID), cr.ResourceVersion
		record.OfficialLost = false
		record.WakeOnPing = cr.Spec.Lifecycle.WakeOnPing
		charged := found && chargesSlot(record)
		retired := record.Retired
		// Starting the deletion changes the generation, which must not revoke a
		// confirmation already recorded: no pod is created for an object being deleted.
		record.Retired = retirementConfirmed(cr) || retired && record.Deleting && !cr.DeletionTimestamp.IsZero()
		if record.Deleting && !record.Retired && cr.Status.Phase == api.PhaseFailed && cr.Status.PodName == "" {
			s.log.WarnContext(ctx, "deleted server lost its pod before its final save was verified; "+
				"it keeps charging its owner's quota until the operator confirms retirement", "server_id", cr.Name)
		}
		previous := server.Phase
		server.Phase = serverPhase(cr.Status.Phase)
		server.GameState = v1.GameState(v1.GameState_value["GAME_STATE_"+strings.TrimPrefix(cr.Status.GameState, "GAME_STATE_")])
		server.OnlinePlayers = max(0, cr.Status.Players)
		server.Address = nil
		if cr.Status.PodIP != "" && cr.Status.Port > 0 &&
			(cr.Status.Phase == api.PhaseReady || cr.Status.Phase == api.PhaseDraining) {
			server.Address = &v1.Address{Host: cr.Status.PodIP, Port: cr.Status.Port}
		}
		if cr.Status.LastActivityTime != nil && (server.LastActiveAt == nil ||
			cr.Status.LastActivityTime.Time.After(server.LastActiveAt.AsTime())) {
			server.LastActiveAt = timestamppb.New(cr.Status.LastActivityTime.Time)
		} else if cr.Status.LastActivityTime == nil && server.OnlinePlayers > 0 {
			server.LastActiveAt = timestamppb.New(s.now())
		}
		if previous != server.Phase {
			if err := s.transition(tx, &record, cr); err != nil {
				return err
			}
		}
		if err := saveServer(tx, record); err != nil {
			return err
		}
		if chargesSlot(record) != charged {
			// A confirmed retirement releases the slot, which may cover a paused server.
			result, err := s.reconcileEntitlements(ctx, tx, server.OwnerUuid)
			if err != nil {
				return err
			}
			released = result.changed
			if record, _, err = get[serverRecord](tx, servers, cr.Name); err != nil {
				return err
			}
			server = record.Server
		}
		if newHostname != "" {
			if err := put(tx, hostnames, newHostname, server.Id, hostnameRecord{Dedicated: true, Verified: true}); err != nil {
				return err
			}
		}
		changed = true
		if found && previous == server.Phase && newHostname == "" {
			return nil
		}
		response, err := hydrateServer(tx, record)
		if err != nil {
			return err
		}
		change := "phase_changed"
		if !found {
			change = "created"
		} else if previous == server.Phase {
			change = "updated"
		}
		return s.queueLifecycle(tx, response, previous, change)
	})
	if changed && err == nil {
		s.hostCache.invalidate(cr.Name, newHostname)
		for _, server := range released {
			s.hostCache.invalidate(server)
		}
	}
	return err
}

func previouslyObserved(candidate, current string) bool {
	if candidate == "" || current == "" {
		return false
	}
	if candidate == current {
		return true
	}
	order, err := resourceversion.CompareResourceVersion(candidate, current)
	return err == nil && order < 0
}

func projectServerSpec(tx transaction, v *v1.Server, cr *api.MinecraftServer) error {
	spec := cr.Spec
	v.Kind, v.GameType, v.TemplateId = kind(spec.Kind), spec.GameType, spec.TemplateRef
	v.DisplayName, v.OwnerUuid, v.Fleet = spec.DisplayName, spec.OwnerUUID, spec.Fleet
	if v.DisplayName == "" {
		v.DisplayName = cr.Name
	}
	v.MaxPlayers, v.Region, v.Resources = spec.MaxPlayers, spec.Placement.Region, resources(spec.MemoryMB, spec.Resources)
	v.Settings = spec.Settings
	template, found, err := get[api.ServerTemplateSpec](tx, templates, spec.TemplateRef)
	if err != nil || !found {
		return err
	}
	if spec.MaxPlayers == 0 {
		v.MaxPlayers = template.MaxPlayers
		if v.MaxPlayers == 0 {
			v.MaxPlayers = 20
		}
	}
	if spec.MemoryMB == 0 && spec.Resources.Limits.Memory().IsZero() {
		v.Resources = resources(template.MemoryMB, template.Resources)
	}
	v.Settings = maps.Clone(template.DefaultSettings)
	if v.Settings == nil {
		v.Settings = make(map[string]string)
	}
	maps.Copy(v.Settings, spec.Settings)
	if v.Region == "" {
		v.Region = template.Placement.Region
	}
	return nil
}

func (s *Service) transition(tx transaction, record *serverRecord, cr *api.MinecraftServer) error {
	switch cr.Status.Phase {
	case api.PhasePending, api.PhaseRestoring, api.PhaseStarting:
		if record.WakeRequestedAt.IsZero() {
			record.WakeRequestedAt = s.now()
		}
	case api.PhaseReady:
		now := s.now()
		if cr.Status.ReadyTime != nil {
			now = cr.Status.ReadyTime.Time
		}
		requested := record.WakeRequestedAt
		if requested.IsZero() && cr.Status.StartedTime != nil {
			requested = cr.Status.StartedTime.Time
		}
		if elapsed := now.Sub(requested); !requested.IsZero() && elapsed >= time.Second && elapsed <= 30*time.Minute {
			if record.BootTime == 0 {
				record.BootTime = elapsed
			} else {
				record.BootTime = (3*record.BootTime + elapsed) / 4
			}
			key := wakeKey(record.Server.Id, requested)
			wake, _, err := get[wakeRecord](tx, wakeEvents, key)
			if err != nil {
				return err
			}
			wake.Requested, wake.Duration = requested, elapsed
			if wake.Source == "" {
				wake.Source = "observed"
			}
			if err := put(tx, wakeEvents, key, record.Server.Id, wake); err != nil {
				return err
			}
		}
		record.WakeRequestedAt = time.Time{}
	case api.PhaseHibernated, api.PhaseTerminated, api.PhaseFailed:
		record.WakeRequestedAt = time.Time{}
	}
	return nil
}

func wakeKey(id string, requested time.Time) string {
	return id + ":" + strconv.FormatInt(requested.UnixNano(), 10)
}

// TemplateEvents supplies informer callbacks for keeping a durable template projection.
func (s *Service) TemplateEvents(ctx context.Context) cache.ResourceEventHandler {
	return cache.ResourceEventHandlerFuncs{
		AddFunc:    func(obj any) { s.handleTemplateEvent(ctx, obj, false) },
		UpdateFunc: func(_, obj any) { s.handleTemplateEvent(ctx, obj, false) },
		DeleteFunc: func(obj any) { s.handleTemplateEvent(ctx, obj, true) },
	}
}

func (s *Service) handleTemplateEvent(ctx context.Context, obj any, deleted bool) {
	if tombstone, ok := obj.(cache.DeletedFinalStateUnknown); ok {
		obj = tombstone.Obj
	}
	cr, ok := obj.(*api.ServerTemplate)
	if !ok || cr.Namespace != s.config.Namespace {
		return
	}
	s.retryObservation(ctx, "ServerTemplate", cr.Name, func(attempt context.Context) error {
		return s.store.Write(attempt, func(tx transaction) error {
			if deleted {
				return tx.remove(templates, cr.Name)
			}
			return put(tx, templates, cr.Name, "", cr.Spec)
		})
	})
}
