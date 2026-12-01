package controlplane

import (
	"cmp"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"maps"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/types/known/timestamppb"
	"k8s.io/apimachinery/pkg/util/validation"
)

const pending = v1.ServerPhase_SERVER_PHASE_PENDING
const hibernated = v1.ServerPhase_SERVER_PHASE_HIBERNATED
const terminated = v1.ServerPhase_SERVER_PHASE_TERMINATED

// CreateServer reserves a hostname and quota and submits a new MinecraftServer.
func (s *Service) CreateServer(ctx context.Context, req *connect.Request[v1.CreateServerRequest]) (*connect.Response[v1.CreateServerResponse], error) {
	msg := req.Msg
	owner, err := actor(ctx, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	if err := validateServerText(msg.DisplayName, msg.Description, ""); err != nil {
		return nil, err
	}
	if msg.Region != "" && len(validation.IsValidLabelValue(msg.Region)) != 0 {
		return nil, invalid("region must be a Kubernetes label value")
	}
	visibility := cmp.Or(msg.Visibility, v1.Visibility_VISIBILITY_UNLISTED)
	if !validVisibility(visibility) {
		return nil, invalid("unknown visibility")
	}
	template, err := s.template(ctx, msg.TemplateId)
	if err != nil {
		return nil, err
	}
	spec := template.Spec
	t := templateMessage(template)
	if t.Kind == v1.ServerKind_SERVER_KIND_UNSPECIFIED || spec.GameType == "" || spec.Image == "" ||
		spec.MemoryMB < 0 || spec.MaxPlayers < 0 {
		return nil, rpcError(connect.CodeFailedPrecondition, "template lacks a valid game, image or resource limit")
	}
	if identity(ctx).Role != "admin" && !t.PlayerCreatable {
		return nil, rpcError(connect.CodePermissionDenied, "template is restricted to administrators")
	}
	if spec.Kind == api.KindPersistent {
		spec.Persistence.Mode = api.PersistenceSnapshot
	}
	if spec.Persistence.Mode == api.PersistenceSnapshot && spec.Kind != api.KindPersistent {
		return nil, rpcError(connect.CodeFailedPrecondition, "only persistent server templates may enable snapshots")
	}
	settings, err := templateSettings(spec, msg.Settings, nil, false)
	if err != nil {
		return nil, err
	}

	var response *v1.Server
	err = s.store.Write(ctx, func(tx transaction) error {
		if identity(ctx).Role != "admin" {
			if err := checkCreateQuota(tx, owner, t, spec.Persistence.Mode); err != nil {
				return err
			}
		}
		id, err := availableServerID(tx)
		if err != nil {
			return err
		}
		display := cmp.Or(strings.TrimSpace(msg.DisplayName), spec.DisplayName, id)
		slug, err := reserveSlug(tx, s.config.PlayDomain, msg.Slug, display, id)
		if err != nil {
			return err
		}
		hostname := slug + "." + s.config.PlayDomain
		spec.Placement.Region = cmp.Or(msg.Region, spec.Placement.Region)
		if spec.Kind == api.KindPersistent {
			spec.Persistence.SnapshotPrefix = "servers/" + id + "/"
		} else {
			spec.Persistence.Mode = api.PersistenceEphemeral
		}
		spec.Lifecycle.DesiredState = api.DesiredRunning
		server := &v1.Server{
			Id: id, Slug: slug, DisplayName: display, Description: msg.Description, OwnerUuid: owner,
			Kind: t.Kind, GameType: t.GameType, TemplateId: t.Id, Visibility: visibility, Phase: pending,
			Resources: t.DefaultResources, MaxPlayers: t.DefaultMaxPlayers,
			Region: spec.Placement.Region, Settings: settings, CreatedAt: timestamppb.New(s.now()),
		}
		record := serverRecord{
			Server: server, WakeOnPing: spec.Lifecycle.WakeOnPing, Managed: true,
			SnapshotPrefix: spec.Persistence.SnapshotPrefix, WakeRequestedAt: s.now(),
		}
		if err := saveServer(tx, record); err != nil {
			return err
		}
		if err := put(tx, hostnames, hostname, id, hostnameRecord{Dedicated: true, Verified: true}); err != nil {
			return err
		}
		// Template-specific image, resources, env, selectors and tolerations are merged by the operator.
		// Specify the fields owned by this server, including computed settings and persistence.
		instance := &api.MinecraftServerSpec{
			ServerID: id, TemplateRef: t.Id, Kind: spec.Kind, GameType: spec.GameType,
			DisplayName: display, OwnerUUID: owner, MemoryMB: t.DefaultResources.MemoryMb,
			MaxPlayers: t.DefaultMaxPlayers, Settings: settings, Persistence: spec.Persistence,
			Lifecycle: spec.Lifecycle, Placement: api.PlacementSpec{Region: spec.Placement.Region},
		}
		if spec.Kind == api.KindPersistent && spec.Placement.PriorityClassName == "" && owner != "" {
			plan, _, err := playerPlan(tx, owner)
			if err != nil {
				return err
			}
			if plan == "free" {
				instance.Placement.PriorityClassName = "nexus-free"
			}
		}
		if err := stageOperation(tx, id, func(op *serverOperation) { op.Create = instance }); err != nil {
			return err
		}
		response, err = hydrateServer(tx, record)
		if err != nil {
			return err
		}
		return s.queueLifecycle(tx, response, v1.ServerPhase_SERVER_PHASE_UNSPECIFIED, "created")
	})
	if err != nil {
		return nil, err
	}
	s.hostCache.invalidate(response.Id, response.Hostnames...)
	s.tryApply(ctx, response.Id)
	return connect.NewResponse(&v1.CreateServerResponse{Server: response}), nil
}

func checkCreateQuota(tx transaction, owner string, t *v1.Template, persistence api.PersistenceMode) error {
	_, plan, err := playerPlan(tx, owner)
	if err != nil {
		return err
	}
	required, err := namedPlan(tx, t.RequiredPlan)
	if err != nil {
		return err
	}
	if plan.Rank < required.Rank || persistence == api.PersistenceSnapshot && !plan.Persistent {
		return rpcError(connect.CodePermissionDenied, "template requires a higher plan")
	}
	if t.DefaultResources.MemoryMb > plan.MaxMemoryMB {
		return rpcError(connect.CodeResourceExhausted, "server exceeds the plan memory limit")
	}
	count, err := ownedCount(tx, owner)
	if err != nil {
		return err
	}
	if count >= plan.MaxOwned {
		return rpcError(connect.CodeResourceExhausted, "plan server limit reached")
	}
	return nil
}

func availableServerID(tx transaction) (string, error) {
	for attempt := 0; attempt < 8; attempt++ {
		id := newServerID()
		_, found, err := tx.get(servers, id)
		if err != nil || !found {
			return id, err
		}
	}
	return "", fmt.Errorf("could not allocate server ID")
}

func validVisibility(v v1.Visibility) bool {
	return v >= v1.Visibility_VISIBILITY_PUBLIC && v <= v1.Visibility_VISIBILITY_PRIVATE
}

func validateServerText(displayName, description, motd string) error {
	if len(displayName) > 128 || len(description) > 4096 || len(motd) > 1024 ||
		strings.ContainsRune(displayName, 0) || strings.ContainsRune(description, 0) || strings.ContainsRune(motd, 0) {
		return invalid("server name, description or MOTD exceeds its limit or contains a NUL character")
	}
	return nil
}

// GetServer returns server metadata, verified routes, and membership.
func (s *Service) GetServer(ctx context.Context, req *connect.Request[v1.GetServerRequest]) (*connect.Response[v1.GetServerResponse], error) {
	response := &v1.GetServerResponse{}
	err := s.store.Read(ctx, func(tx transaction) error {
		server, err := readServer(tx, req.Msg.Id)
		if err != nil {
			return err
		}
		response.Server, err = hydrateServer(tx, server)
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

// ListServers filters and paginates the network catalog.
func (s *Service) ListServers(ctx context.Context, req *connect.Request[v1.ListServersRequest]) (*connect.Response[v1.ListServersResponse], error) {
	msg := req.Msg
	viewer, err := optionalPlayerID(msg.ViewerUuid)
	if err != nil {
		return nil, err
	}
	owner, err := optionalPlayerID(msg.OwnerUuid)
	if err != nil {
		return nil, err
	}
	order := cmp.Or(msg.OrderBy, "players_desc")
	if order != "players_desc" && order != "created_desc" && order != "name_asc" {
		return nil, invalid("unknown server ordering")
	}
	limit := cmp.Or(msg.Page.GetPageSize(), 50)
	if limit < 0 || limit > 200 {
		return nil, invalid("page_size must be between 1 and 200")
	}
	cursor, err := decodeCursor(msg.Page.GetPageToken(), order)
	if err != nil {
		return nil, err
	}
	response := &v1.ListServersResponse{}
	search := strings.ToLower(strings.TrimSpace(msg.Search))
	err = s.store.Read(ctx, func(tx transaction) error {
		records, err := scan[serverRecord](tx, servers, owner)
		if err != nil {
			return err
		}
		var matched []*v1.Server
		for _, row := range records {
			v := row.value.Server
			if row.value.Deleting || msg.PublicOnly && v.Visibility != v1.Visibility_VISIBILITY_PUBLIC ||
				len(msg.Kinds) > 0 && !slices.Contains(msg.Kinds, v.Kind) ||
				len(msg.GameTypes) > 0 && !slices.Contains(msg.GameTypes, v.GameType) ||
				len(msg.Phases) > 0 && !slices.Contains(msg.Phases, v.Phase) ||
				search != "" && !strings.Contains(strings.ToLower(v.DisplayName+" "+v.Slug+" "+v.Description), search) ||
				cursor != nil && compareCursor(cursorFor(v, order), *cursor) <= 0 {
				continue
			}
			if viewer != "" && v.Visibility != v1.Visibility_VISIBILITY_PUBLIC && v.OwnerUuid != viewer {
				_, member, err := tx.get(serverMembers, memberKey(v.Id, viewer))
				if err != nil {
					return err
				}
				if !member {
					continue
				}
			}
			matched = append(matched, v)
		}
		slices.SortFunc(matched, func(a, b *v1.Server) int {
			return compareCursor(cursorFor(a, order), cursorFor(b, order))
		})
		for _, v := range matched[:min(len(matched), int(limit))] {
			full, err := hydrateServer(tx, serverRecord{Server: v})
			if err != nil {
				return err
			}
			response.Servers = append(response.Servers, full)
		}
		if len(matched) > int(limit) {
			token, err := json.Marshal(cursorFor(matched[limit-1], order))
			if err != nil {
				return err
			}
			response.NextPageToken = base64.RawURLEncoding.EncodeToString(token)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

type serverCursor struct {
	Order string `json:"order"`
	ID    string `json:"id"`
	Text  string `json:"text,omitempty"`
	Count int32  `json:"count,omitempty"`
	Sec   int64  `json:"sec,omitempty"`
	Nano  int32  `json:"nano,omitempty"`
}

func decodeCursor(token, order string) (*serverCursor, error) {
	if token == "" {
		return nil, nil
	}
	if len(token) > 1024 {
		return nil, invalid("invalid page token")
	}
	raw, err := base64.RawURLEncoding.DecodeString(token)
	var cursor serverCursor
	if err != nil || json.Unmarshal(raw, &cursor) != nil || cursor.Order != order || !validLabel(cursor.ID) {
		return nil, invalid("invalid page token")
	}
	return &cursor, nil
}

func cursorFor(v *v1.Server, order string) serverCursor {
	cursor := serverCursor{Order: order, ID: v.Id}
	switch order {
	case "created_desc":
		cursor.Sec, cursor.Nano = v.CreatedAt.GetSeconds(), v.CreatedAt.GetNanos()
	case "name_asc":
		cursor.Text = strings.ToLower(v.DisplayName)
	default:
		cursor.Count = v.OnlinePlayers
	}
	return cursor
}

func compareCursor(a, b serverCursor) int {
	return cmp.Or(cmp.Compare(b.Count, a.Count), cmp.Compare(b.Sec, a.Sec),
		cmp.Compare(b.Nano, a.Nano), cmp.Compare(a.Text, b.Text), cmp.Compare(a.ID, b.ID))
}

func memberKey(server, player string) string { return server + ":" + player }

func authorizeServer(ctx context.Context, server *v1.Server, player string, memberAllowed bool) error {
	if identity(ctx).Role == "admin" || player != "" && (server.OwnerUuid == player ||
		memberAllowed && slices.Contains(server.MemberUuids, player)) {
		return nil
	}
	return rpcError(connect.CodePermissionDenied, "you do not have permission to manage this server")
}

// UpdateServer changes owner-managed presentation, settings, and membership.
func (s *Service) UpdateServer(ctx context.Context, req *connect.Request[v1.UpdateServerRequest]) (*connect.Response[v1.UpdateServerResponse], error) {
	msg := req.Msg
	player, err := actor(ctx, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	if err := validateServerText(msg.GetDisplayName(), msg.GetDescription(), msg.GetMotd()); err != nil {
		return nil, err
	}
	if msg.DisplayName != nil && strings.TrimSpace(*msg.DisplayName) == "" {
		return nil, invalid("display_name cannot be empty")
	}
	if msg.Visibility != nil && !validVisibility(*msg.Visibility) {
		return nil, invalid("unknown visibility")
	}
	if len(msg.AddMemberUuids)+len(msg.RemoveMemberUuids)+len(msg.AddAdminMemberUuids)+len(msg.RemoveAdminMemberUuids) > 256 {
		return nil, invalid("too many membership changes")
	}
	scoped := scopedPersistent(identity(ctx))
	membershipChange := len(msg.AddMemberUuids)+len(msg.RemoveMemberUuids)+
		len(msg.AddAdminMemberUuids)+len(msg.RemoveAdminMemberUuids) != 0
	if membershipChange && !trustedRosterActor(ctx) {
		return nil, rpcError(connect.CodePermissionDenied, "membership changes require a trusted player session")
	}
	if scoped && (msg.DisplayName != nil || msg.Description != nil || len(msg.Settings) != 0) {
		return nil, rpcError(connect.CodePermissionDenied, "that field cannot be updated from the server")
	}

	var templateID string
	var template *api.ServerTemplate
	if len(msg.Settings) > 0 {
		err = s.store.Read(ctx, func(tx transaction) error {
			record, err := readServer(tx, msg.Id)
			if err != nil {
				return err
			}
			templateID = record.Server.TemplateId
			return authorizeServer(ctx, record.Server, player, false)
		})
		if err != nil {
			return nil, err
		}
		template, err = s.template(ctx, templateID)
		if err != nil {
			return nil, err
		}
	}

	var response *v1.Server
	err = s.store.Write(ctx, func(tx transaction) error {
		record, err := readServer(tx, msg.Id)
		if err != nil {
			return err
		}
		v := record.Server
		if scoped && !s.worldActor(v, player) {
			return rpcError(connect.CodePermissionDenied, "a current owner or administrator session on this world is required")
		}
		if err := authorizeServer(ctx, v, player, false); err != nil &&
			!(scoped && isPersistentAdmin(v, player)) {
			return err
		}
		if msg.DisplayName != nil {
			v.DisplayName = strings.TrimSpace(*msg.DisplayName)
		}
		if msg.Description != nil {
			v.Description = *msg.Description
		}
		if msg.Visibility != nil {
			v.Visibility = *msg.Visibility
		}
		if msg.Motd != nil {
			v.Motd = *msg.Motd
		}
		if template != nil {
			if template.Name != v.TemplateId {
				return rpcError(connect.CodeAborted, "server template changed, retry")
			}
			v.Settings, err = templateSettings(template.Spec, msg.Settings, v.Settings, true)
			if err != nil {
				return err
			}
		}
		for _, raw := range msg.AddMemberUuids {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			if id != v.OwnerUuid {
				if err := put(tx, serverMembers, memberKey(v.Id, id), v.Id, id); err != nil {
					return err
				}
			}
		}
		for _, raw := range msg.RemoveMemberUuids {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			if err := tx.remove(serverMembers, memberKey(v.Id, id)); err != nil {
				return err
			}
			v.AdminMemberUuids = slices.DeleteFunc(v.AdminMemberUuids, func(admin string) bool { return admin == id })
		}
		for _, raw := range msg.AddAdminMemberUuids {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			if v.Kind != v1.ServerKind_SERVER_KIND_PERSISTENT {
				return rpcError(connect.CodeFailedPrecondition, "admin memberships are for persistent servers")
			}
			_, member, err := tx.get(serverMembers, memberKey(v.Id, id))
			if err != nil {
				return err
			}
			if !member {
				return rpcError(connect.CodeFailedPrecondition, "an admin must be a current member")
			}
			if !slices.Contains(v.AdminMemberUuids, id) {
				v.AdminMemberUuids = append(v.AdminMemberUuids, id)
			}
		}
		for _, raw := range msg.RemoveAdminMemberUuids {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			v.AdminMemberUuids = slices.DeleteFunc(v.AdminMemberUuids, func(admin string) bool { return admin == id })
		}
		slices.Sort(v.AdminMemberUuids)
		if msg.DisplayName != nil || template != nil {
			if err := stageOperation(tx, v.Id, func(op *serverOperation) {
				if msg.DisplayName != nil {
					op.DisplayName = &v.DisplayName
				}
				if template != nil {
					settings := maps.Clone(v.Settings)
					op.Settings = &settings
				}
			}); err != nil {
				return err
			}
		}
		if err := saveServer(tx, record); err != nil {
			return err
		}
		response, err = hydrateServer(tx, record)
		if err != nil {
			return err
		}
		return s.queueLifecycle(tx, response, response.Phase, "updated")
	})
	if err != nil {
		return nil, err
	}
	s.hostCache.invalidate(msg.Id)
	s.tryApply(ctx, msg.Id)
	return connect.NewResponse(&v1.UpdateServerResponse{Server: response}), nil
}

func isPersistentAdmin(server *v1.Server, player string) bool {
	return server.Kind == v1.ServerKind_SERVER_KIND_PERSISTENT && slices.Contains(server.AdminMemberUuids, player)
}

func (s *Service) worldActor(server *v1.Server, player string) bool {
	return server.Kind == v1.ServerKind_SERVER_KIND_PERSISTENT && player != "" &&
		(server.OwnerUuid == player || isPersistentAdmin(server, player)) &&
		s.bus != nil && s.bus.PlayerServer(player) == server.Id
}

// StartServer requests a running instance. Owners and members can start their server.
func (s *Service) StartServer(ctx context.Context, req *connect.Request[v1.StartServerRequest]) (*connect.Response[v1.StartServerResponse], error) {
	server, err := s.changeState(ctx, req.Msg.Id, req.Msg.ActorUuid, true)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.StartServerResponse{Server: server}), nil
}

// StopServer hibernates a persistent world or terminates an ephemeral instance.
func (s *Service) StopServer(ctx context.Context, req *connect.Request[v1.StopServerRequest]) (*connect.Response[v1.StopServerResponse], error) {
	server, err := s.changeState(ctx, req.Msg.Id, req.Msg.ActorUuid, false)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.StopServerResponse{Server: server}), nil
}

func (s *Service) changeState(ctx context.Context, id, actorUUID string, start bool) (*v1.Server, error) {
	player, err := actor(ctx, actorUUID)
	if err != nil {
		return nil, err
	}
	var response *v1.Server
	err = s.store.Write(ctx, func(tx transaction) error {
		record, err := readServer(tx, id)
		if err != nil {
			return err
		}
		response, err = hydrateServer(tx, record)
		if err != nil {
			return err
		}
		scoped := scopedPersistent(identity(ctx))
		if scoped && (start || !s.worldActor(response, player)) {
			return rpcError(connect.CodePermissionDenied, "a current owner or administrator session on this world is required")
		}
		scopedAdminStop := scoped && isPersistentAdmin(response, player)
		if err := authorizeServer(ctx, response, player, start); err != nil && !scopedAdminStop {
			if !start || !allowsGuestWake(response, player) {
				return err
			}
			response = publicServer(response)
			switch response.Phase {
			case hibernated:
				now := s.now()
				if wakeInFlight(record, now) {
					return nil
				}
				if guestWakeLimited(record, now, s.config.PingCooldown) {
					return rpcError(connect.CodeResourceExhausted, "guest wakes are rate limited for this server")
				}
				return s.recordWake(tx, &record, "guest-start")
			case pending, v1.ServerPhase_SERVER_PHASE_RESTORING, v1.ServerPhase_SERVER_PHASE_STARTING,
				v1.ServerPhase_SERVER_PHASE_READY:
				return nil
			default:
				return rpcError(connect.CodeFailedPrecondition, "server is unavailable to wake")
			}
		}
		if response.Phase == terminated {
			if start {
				return rpcError(connect.CodeFailedPrecondition, "a terminated server cannot be restarted")
			}
			return nil
		}
		if start && response.Phase == hibernated {
			return s.recordWake(tx, &record, "start")
		}
		desired := api.DesiredRunning
		if !start {
			desired = api.DesiredTerminated
			if response.Kind == v1.ServerKind_SERVER_KIND_PERSISTENT {
				desired = api.DesiredHibernated
			}
			record.WakeRequestedAt = time.Time{}
			if err := saveServer(tx, record); err != nil {
				return err
			}
		}
		return stageOperation(tx, id, func(op *serverOperation) { op.Desired = desired })
	})
	if err != nil {
		return nil, err
	}
	s.hostCache.invalidate(id)
	s.tryApply(ctx, id)
	return response, nil
}

// DeleteServer retires the runtime and deletes the server after the operator removes its pod.
func (s *Service) DeleteServer(ctx context.Context, req *connect.Request[v1.DeleteServerRequest]) (*connect.Response[v1.DeleteServerResponse], error) {
	msg := req.Msg
	if !validLabel(msg.Id) {
		return nil, invalid("id must be a server DNS label")
	}
	player, err := actor(ctx, msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	err = s.store.Write(ctx, func(tx transaction) error {
		record, found, err := get[serverRecord](tx, servers, msg.Id)
		if err != nil {
			return err
		}
		if !found {
			return rpcError(connect.CodeNotFound, "server not found")
		}
		if err := authorizeServer(ctx, record.Server, player, false); err != nil {
			return err
		}
		if record.Deleting {
			return nil
		}
		record.Deleting = true
		if err := saveServer(tx, record); err != nil {
			return err
		}
		return stageOperation(tx, msg.Id, func(op *serverOperation) { op.Delete = true })
	})
	if err != nil {
		return nil, err
	}
	s.hostCache.invalidate(msg.Id)
	s.tryApply(ctx, msg.Id)
	return connect.NewResponse(&v1.DeleteServerResponse{}), nil
}
