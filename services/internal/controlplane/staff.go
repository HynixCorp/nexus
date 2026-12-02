package controlplane

import (
	"cmp"
	"context"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// StaffAuditReader reads a bounded, filtered page of staff activity from its owning store.
type StaffAuditReader func(context.Context, *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error)

type staffPanel struct {
	nexusv1connect.UnimplementedStaffServiceHandler
	service *Service
	audits  map[v1.StaffAuditSource]StaffAuditReader
	mute    time.Duration
}

// StaffHandler mounts the browser-only staff API. The outer webauth middleware
// verifies the same-origin session before the handler reads its current roles.
func (s *Service) StaffHandler(helperMute time.Duration, audits map[v1.StaffAuditSource]StaffAuditReader) (string, http.Handler) {
	panel := staffPanel{service: s, mute: helperMute, audits: audits}
	return nexusv1connect.NewStaffServiceHandler(panel, connect.WithReadMaxBytes(8<<10))
}

func (p staffPanel) authorize(ctx context.Context, minimum roles.Rank) (roles.Rank, error) {
	id := webauth.Session(ctx).GetPlayer().GetUuid()
	if id == "" {
		return roles.None, rpcError(connect.CodeUnauthenticated, "a browser session is required")
	}
	held, err := p.service.PlayerRoleIDs(ctx, id)
	if err != nil {
		return roles.None, rpcError(connect.CodeUnavailable, "player roles are unavailable")
	}
	rank := roles.RankOf(held)
	if rank < minimum {
		return roles.None, rpcError(connect.CodePermissionDenied, "your network role cannot access this staff view")
	}
	return rank, nil
}

var staffPlayerName = regexp.MustCompile(`^[A-Za-z0-9_]{1,16}$`)

func (p staffPanel) LookupStaffPlayer(ctx context.Context, req *connect.Request[v1.LookupStaffPlayerRequest]) (*connect.Response[v1.LookupStaffPlayerResponse], error) {
	rank, err := p.authorize(ctx, roles.Helper)
	if err != nil {
		return nil, err
	}
	query := strings.TrimSpace(req.Msg.Query)
	id, err := playerID(query)
	bus, _ := p.service.bus.(*NATSBus)
	directory := SocialDirectory{Service: p.service, Bus: bus}
	var known *v1.PlayerRef
	if err != nil {
		if !staffPlayerName.MatchString(query) {
			return nil, invalid("enter a Minecraft name or UUID")
		}
		known, err = directory.Lookup(ctx, query)
		if err != nil {
			return nil, err
		}
		if known == nil {
			return nil, rpcError(connect.CodeNotFound, "no player with this name has joined Nexus")
		}
		id = known.Uuid
	}
	pr, err := p.service.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: id}))
	if err != nil {
		return nil, err
	}
	profile := pr.Msg.Profile
	if profile.Name == "" && known != nil {
		profile.Name = known.Name
	}
	out := &v1.LookupStaffPlayerResponse{Profile: profile, HelperMuteMaxSeconds: int64(p.mute / time.Second)}
	if rank >= roles.Moderator {
		if bus != nil {
			out.PresenceAvailable = bus.playerSync.Load() && bus.conn.IsConnected()
		} else {
			out.PresenceAvailable = p.service.bus.Ready()
		}
		if out.PresenceAvailable {
			out.CurrentServerId = p.service.bus.PlayerServer(id)
		}
	}
	return connect.NewResponse(out), nil
}

func (p staffPanel) ListStaffAudit(ctx context.Context, req *connect.Request[v1.ListStaffAuditRequest]) (*connect.Response[v1.ListStaffAuditResponse], error) {
	q := req.Msg
	minimum := roles.Moderator
	if q.Source == v1.StaffAuditSource_STAFF_AUDIT_SOURCE_HOSTING_CONSOLE || q.Source == v1.StaffAuditSource_STAFF_AUDIT_SOURCE_RANKED_REVIEWS {
		minimum = roles.Admin
	}
	if _, err := p.authorize(ctx, minimum); err != nil {
		return nil, err
	}
	for _, filter := range []string{q.Actor, q.Target, q.Action} {
		if len(filter) > 256 || strings.ContainsRune(filter, 0) {
			return nil, invalid("audit filters accept up to 256 bytes")
		}
	}
	var reader StaffAuditReader
	switch q.Source {
	case v1.StaffAuditSource_STAFF_AUDIT_SOURCE_ROLES, v1.StaffAuditSource_STAFF_AUDIT_SOURCE_HOSTING_CONSOLE:
		reader = p.service.staffControlAudit
	case v1.StaffAuditSource_STAFF_AUDIT_SOURCE_MODERATION, v1.StaffAuditSource_STAFF_AUDIT_SOURCE_TOURNAMENTS,
		v1.StaffAuditSource_STAFF_AUDIT_SOURCE_RANKED_REVIEWS:
		reader = p.audits[q.Source]
	default:
		return nil, invalid("select an audit source")
	}
	if reader == nil {
		return nil, rpcError(connect.CodeUnimplemented, "this audit source is unavailable")
	}
	entries, err := reader(ctx, q)
	if err != nil {
		p.service.log.ErrorContext(ctx, "staff audit read failed", "source", q.Source.String(), "error", err)
		return nil, rpcError(connect.CodeInternal, "staff audit could not be loaded")
	}
	return connect.NewResponse(&v1.ListStaffAuditResponse{Entries: entries[:min(len(entries), 100)], Truncated: len(entries) > 100}), nil
}

func (s *Service) staffControlAudit(ctx context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	var entries []*v1.StaffAuditEntry
	err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		if q.Source == v1.StaffAuditSource_STAFF_AUDIT_SOURCE_ROLES {
			entries, err = roleAudit(tx, q)
		} else {
			entries, err = consoleAudit(tx, q)
		}
		return err
	})
	return entries, err
}

func roleAudit(tx transaction, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	if q.Action != "" && q.Action != "SetPlayerRoles" {
		return nil, nil
	}
	var records []record[roleChange]
	var err error
	if pg, ok := tx.(postgresTx); ok {
		records, err = staffAuditDocuments[roleChange](pg, `SELECT id, group_id, document FROM player_role_changes
			WHERE ($1='' OR document->>'actor'=$1) AND ($2='' OR group_id=$2)
			ORDER BY (document->>'at')::timestamptz DESC, id DESC LIMIT 101`, q.Actor, q.Target)
	} else {
		records, err = scan[roleChange](tx, playerRoleChanges, q.Target)
	}
	var entries []*v1.StaffAuditEntry
	for _, r := range records {
		a := r.value
		if q.Actor == "" || a.Actor == q.Actor {
			detail := cmp.Or(strings.Join(a.Before, ", "), "No roles") + " → " + cmp.Or(strings.Join(a.After, ", "), "No roles")
			if a.Reason != "" {
				detail += " · " + a.Reason
			}
			entries = append(entries, &v1.StaffAuditEntry{At: timestamppb.New(a.At), Actor: a.Actor, Action: "SetPlayerRoles", Target: a.Target, Result: "ok", Detail: detail})
		}
	}
	return newestStaffAudit(entries), err
}

func consoleAudit(tx transaction, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	var records []record[consoleAuditRecord]
	var err error
	if pg, ok := tx.(postgresTx); ok {
		records, err = staffAuditDocuments[consoleAuditRecord](pg, `SELECT id, group_id, document FROM hosting_console_audit
			WHERE ($1='' OR document->>'Actor'=$1) AND ($2='' OR group_id=$2) AND ($3='' OR document->>'Command'=$3)
			ORDER BY (document->>'At')::timestamptz DESC, id DESC LIMIT 101`, q.Actor, q.Target, q.Action)
	} else {
		records, err = scan[consoleAuditRecord](tx, hostingAudit, q.Target)
	}
	var entries []*v1.StaffAuditEntry
	for _, r := range records {
		a := r.value
		if (q.Actor == "" || a.Actor == q.Actor) && (q.Action == "" || a.Command == q.Action) {
			entries = append(entries, &v1.StaffAuditEntry{At: timestamppb.New(a.At), Actor: a.Actor, Action: a.Command, Target: r.group, Result: a.Result})
		}
	}
	return newestStaffAudit(entries), err
}

func staffAuditDocuments[T any](pg postgresTx, query string, args ...any) ([]record[T], error) {
	rows, err := pg.tx.Query(pg.ctx, query, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (record[T], error) {
		var r record[T]
		err := row.Scan(&r.id, &r.group, &r.value)
		return r, err
	})
}

func newestStaffAudit(entries []*v1.StaffAuditEntry) []*v1.StaffAuditEntry {
	slices.SortStableFunc(entries, func(a, b *v1.StaffAuditEntry) int { return b.At.AsTime().Compare(a.At.AsTime()) })
	return entries[:min(len(entries), 101)]
}

func (p staffPanel) GetStaffOverview(ctx context.Context, _ *connect.Request[v1.GetStaffOverviewRequest]) (*connect.Response[v1.GetStaffOverviewResponse], error) {
	if _, err := p.authorize(ctx, roles.Admin); err != nil {
		return nil, err
	}
	s := p.service
	out := &v1.GetStaffOverviewResponse{LiveCountsAvailable: s.bus.Ready()}
	players := make(map[string]bool)
	heartbeats := make(map[string]*v1.ServerHeartbeatEvent)
	if out.LiveCountsAvailable {
		for _, live := range s.bus.Servers() {
			event := live.Event
			heartbeats[event.GetServerId()] = event
			for _, player := range event.GetHeartbeat().GetPlayers() {
				if player.Uuid != "" {
					players[player.Uuid] = true
				}
			}
		}
		out.ReportingServers, out.OnlinePlayers = int32(len(heartbeats)), int32(len(players))
	}
	if s.catalog != nil {
		var fleets api.ServerFleetList
		if err := s.catalog.List(ctx, &fleets, client.InNamespace(s.config.Namespace)); err != nil {
			return nil, rpcError(connect.CodeUnavailable, "fleet status is unavailable")
		}
		for _, fleet := range fleets.Items {
			status := fleet.Status
			out.Fleets = append(out.Fleets, &v1.StaffFleetOverview{Id: fleet.Name, Template: fleet.Spec.TemplateRef,
				Replicas: status.Replicas, Ready: status.ReadyReplicas, Joinable: status.JoinableReplicas,
				InGame: status.InGameReplicas, Players: status.Players})
		}
		slices.SortFunc(out.Fleets, func(a, b *v1.StaffFleetOverview) int { return strings.Compare(a.Id, b.Id) })
	}
	var token string
	for {
		page, err := s.ListServers(ctx, connect.NewRequest(&v1.ListServersRequest{OfficialOnly: true,
			OrderBy: "name_asc", Page: &v1.PageRequest{PageSize: 200, PageToken: token}}))
		if err != nil {
			return nil, err
		}
		for _, realm := range page.Msg.Servers {
			var count int32
			if event := heartbeats[realm.Id]; event != nil && proto.Equal(realm.Address, event.Address) {
				count = int32(len(event.GetHeartbeat().GetPlayers()))
			}
			out.OfficialRealms = append(out.OfficialRealms, &v1.StaffRealmOverview{Id: realm.Id, Name: realm.DisplayName, Realm: realm.Slug, Phase: realm.Phase, Players: count})
		}
		token = page.Msg.NextPageToken
		if token == "" {
			break
		}
	}
	return connect.NewResponse(out), nil
}
