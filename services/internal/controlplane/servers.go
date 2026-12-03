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
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/types/known/timestamppb"
	"k8s.io/apimachinery/pkg/util/validation"
)

const pending = v1.ServerPhase_SERVER_PHASE_PENDING
const hibernated = v1.ServerPhase_SERVER_PHASE_HIBERNATED
const terminated = v1.ServerPhase_SERVER_PHASE_TERMINATED

// CreateServer reserves a hostname and quota and submits a new MinecraftServer.
func (s *Service) CreateServer(ctx context.Context, req *connect.Request[v1.CreateServerRequest]) (*connect.Response[v1.CreateServerResponse], error) {
	return s.createServer(ctx, req.Msg, nil)
}

// createServer keeps hostname reservation, ownership and staging identical for
// player-hosted and declaratively hosted servers.
func (s *Service) createServer(ctx context.Context, msg *v1.CreateServerRequest, official *officialServer) (*connect.Response[v1.CreateServerResponse], error) {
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
	if msg.Visibility != v1.Visibility_VISIBILITY_UNSPECIFIED && !validVisibility(msg.Visibility) {
		return nil, invalid("unknown visibility")
	}
	template, err := s.template(ctx, msg.TemplateId)
	if err != nil {
		return nil, err
	}
	spec := template.Spec
	t := templateMessage(template)
	visibility := cmp.Or(msg.Visibility, t.DefaultVisibility, v1.Visibility_VISIBILITY_UNLISTED)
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

	administrator := identity(ctx).Role == "admin"
	if official != nil {
		if err := official.applyDefaults(&spec, t.DefaultResources); err != nil {
			return nil, err
		}
	}
	var response *v1.Server
	err = s.store.Write(ctx, func(tx transaction) error {
		if official != nil {
			record, err := tx.officialRealm(msg.Slug)
			if err != nil {
				return err
			}
			if record.Server != nil {
				response, err = hydrateServer(tx, record)
				return err
			}
		}
		templateRegion := spec.Placement.Region
		if !administrator {
			if err := s.checkCreateQuota(ctx, tx, owner, t, spec.Persistence.Mode); err != nil {
				return err
			}
			if err := s.checkRegion(tx, owner, msg.Region, templateRegion); err != nil {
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
		spec.Placement.Region = cmp.Or(msg.Region, templateRegion)
		if spec.Kind == api.KindPersistent {
			spec.Persistence.SnapshotPrefix = snapshotPrefix(id)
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
			RequiredPlan: t.RequiredPlan, TemplateRegion: templateRegion,
			PlanExempt: administrator && owner != "",
		}
		if spec.Kind == api.KindPersistent {
			record.SnapshotTarget = s.snapshotTarget
		}
		if official != nil {
			record.OfficialKey = msg.Slug
			server.Tags = append(server.Tags, officialRealmTag)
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
		if official != nil {
			setOfficialMemory(instance, t.DefaultResources.MemoryMb)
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

func (s *Service) checkCreateQuota(ctx context.Context, tx transaction, owner string, t *v1.Template, persistence api.PersistenceMode) error {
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
	owned, err := scan[serverRecord](tx, servers, owner)
	if err != nil {
		return err
	}
	slots := hostingSlots{general: int64(plan.MaxOwned)}
	if privateGame(t.Kind) || slices.ContainsFunc(owned, func(item record[serverRecord]) bool {
		return privateGame(item.value.Server.Kind) && chargesSlot(item.value)
	}) {
		slots.private, err = s.extraPrivateSlots(ctx, tx, owner)
		if err != nil {
			return err
		}
	}
	for _, item := range owned {
		if chargesSlot(item.value) {
			slots.use(item.value.Server.Kind)
		}
	}
	if !slots.available(t.Kind) {
		// A deleted server keeps its slot until its runtime is confirmed gone.
		return rpcError(connect.CodeResourceExhausted,
			"plan server limit reached (a deleted server counts until it has finished shutting down)")
	}
	return nil
}

func availableServerID(tx transaction) (string, error) {
	for attempt := 0; attempt < 8; attempt++ {
		id := newServerID()
		_, found, err := tx.get(servers, id)
		if err != nil {
			return "", err
		}
		if !found {
			// An ID whose storage is still being purged must not be handed out again.
			_, found, err = tx.get(snapshotCleanups, id)
			if err != nil || !found {
				return id, err
			}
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
	if limit < 1 || limit > 200 {
		return nil, invalid("page_size must be between 1 and 200")
	}
	cursor, err := decodeCursor(msg.Page.GetPageToken(), order)
	if err != nil {
		return nil, err
	}
	query := serverQuery{
		owner: owner, viewer: viewer, search: strings.ToLower(strings.TrimSpace(msg.Search)), order: order,
		publicOnly: msg.PublicOnly, kinds: msg.Kinds, gameTypes: msg.GameTypes, phases: msg.Phases,
		officialOnly: msg.OfficialOnly, includeOfficial: msg.IncludeOfficial,
		includeDeleting: msg.OfficialOnly && identity(ctx).Role == "admin",
		cursor:          cursor, limit: int(limit) + 1,
	}
	response := &v1.ListServersResponse{}
	err = s.store.Read(ctx, func(tx transaction) error {
		// The store filters, orders and limits. One extra row reveals whether another page exists.
		page, err := tx.listServers(query)
		if err != nil {
			return err
		}
		if len(page) > int(limit) {
			page = page[:limit]
			token, err := json.Marshal(page[limit-1].cursor)
			if err != nil {
				return err
			}
			response.NextPageToken = base64.RawURLEncoding.EncodeToString(token)
		}
		response.Servers, err = hydrateDirectoryPage(tx, page)
		return err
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
		if record.OfficialKey != "" {
			return rpcError(connect.CodeFailedPrecondition, "update this realm through officialServers")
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
	// denied is returned after the transaction commits, so that the entitlement
	// reconciliation that produced it is kept.
	var denied error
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
			// A guest learns only what the public directory shows and whether the wake was accepted.
			response = publicServer(response)
			switch response.Phase {
			case hibernated:
				now := s.now()
				if wakeInFlight(record, now) {
					return nil
				}
				if busy, err := s.hostingBusy(tx, id); err != nil || busy {
					if err != nil {
						return err
					}
					return rpcError(connect.CodeFailedPrecondition, "server is unavailable to wake")
				}
				if guestWakeLimited(record, now, s.config.PingCooldown) {
					return rpcError(connect.CodeResourceExhausted, "guest wakes are rate limited for this server")
				}
				if over, err := s.overQuota(ctx, tx, &record); err != nil || over {
					if over {
						denied = rpcError(connect.CodeFailedPrecondition, "server is unavailable to wake")
					}
					return err
				}
				return s.recordWake(tx, &record, "guest-start")
			case pending, v1.ServerPhase_SERVER_PHASE_RESTORING, v1.ServerPhase_SERVER_PHASE_STARTING,
				v1.ServerPhase_SERVER_PHASE_READY:
				return nil
			default:
				return rpcError(connect.CodeFailedPrecondition, "server is unavailable to wake")
			}
		}
		if busy, err := s.hostingBusy(tx, id); err != nil || busy {
			if err != nil {
				return err
			}
			return rpcError(connect.CodeFailedPrecondition, "a world hosting operation is in progress")
		}
		if response.Phase == terminated {
			if start {
				return rpcError(connect.CodeFailedPrecondition, "a terminated server cannot be restarted")
			}
			return nil
		}
		if start && identity(ctx).Role != "admin" {
			// Every start is checked against the owner's current plan, including
			// one that would cancel a pending hibernation.
			if over, err := s.overQuota(ctx, tx, &record); err != nil || over {
				if over {
					denied = errOverQuota()
				}
				return err
			}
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
	if denied != nil {
		return nil, denied
	}
	return response, nil
}

// DeleteServer retires the runtime and deletes the server after the operator removes its pod.
func (s *Service) DeleteServer(ctx context.Context, req *connect.Request[v1.DeleteServerRequest]) (*connect.Response[v1.DeleteServerResponse], error) {
	return s.deleteServer(ctx, req.Msg, "")
}

func (s *Service) deleteServer(ctx context.Context, msg *v1.DeleteServerRequest, officialKey string) (*connect.Response[v1.DeleteServerResponse], error) {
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
		if busy, err := s.hostingBusy(tx, msg.Id); err != nil || busy {
			if err != nil {
				return err
			}
			return rpcError(connect.CodeFailedPrecondition, "a world hosting operation is in progress")
		}
		if record.OfficialKey != officialKey {
			return rpcError(connect.CodeFailedPrecondition, "delete this realm through officialServers with its expected server ID")
		}
		if record.Deleting {
			return nil
		}
		record.Deleting = true
		// The informer may still project a hibernation that a recent wake superseded.
		record.Retired = false
		if officialKey != "" {
			record.Server.Tags = append(record.Server.Tags, "retiring")
		}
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
