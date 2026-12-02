package moderation

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/durationpb"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	player = "11111111-1111-4111-8111-111111111111"
	alt    = "22222222-2222-4222-8222-222222222222"
	staff1 = "33333333-3333-4333-8333-333333333333"
	staff2 = "44444444-4444-4444-8444-444444444444"
	digest = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
)

// testProfiles is a concurrency-safe role directory. A player without an entry has an
// empty profile, and "missing" and "broken" simulate an absent profile and an outage.
type testProfiles struct {
	mu    sync.Mutex
	roles map[string][]string
}

func profilesOf(roles map[string][]string) *testProfiles { return &testProfiles{roles: roles} }

func (p *testProfiles) set(player string, roles ...string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.roles[player] = roles
}

func (p *testProfiles) GetProfile(_ context.Context, req *connect.Request[v1.GetProfileRequest]) (*connect.Response[v1.GetProfileResponse], error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	roles := p.roles[req.Msg.Uuid]
	switch {
	case slices.Contains(roles, "missing"):
		return nil, connect.NewError(connect.CodeNotFound, errors.New("no profile"))
	case slices.Contains(roles, "broken"):
		return nil, errors.New("profile store offline")
	}
	return connect.NewResponse(&v1.GetProfileResponse{Profile: &v1.PlayerProfile{Uuid: req.Msg.Uuid, Roles: roles}}), nil
}

type fixture struct {
	client   nexusv1connect.ModerationServiceClient
	ctx      context.Context
	clock    *time.Time
	key      ed25519.PrivateKey
	profiles *testProfiles
}

// testReportPolicy keeps both windows well inside a one-hour test credential.
var testReportPolicy = ReportPolicy{Limit: 3, Window: 10 * time.Minute, DuplicateWindow: 20 * time.Minute}

func newFixture(t *testing.T, store Store) fixture {
	t.Helper()
	pub, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	now := time.Now().UTC().Truncate(time.Second)
	profiles := profilesOf(map[string][]string{staff1: {"moderator"}, staff2: {"moderator"}})
	svc := &service{profiles: profiles, store: store, reports: testReportPolicy, helperMute: DefaultHelperMuteLimit,
		now: func() time.Time { return now }, log: slog.Default()}
	mux := http.NewServeMux()
	mux.Handle(nexusv1connect.NewModerationServiceHandler(svc, connect.WithInterceptors(svc.authorize(pub))))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	return fixture{nexusv1connect.NewModerationServiceClient(server.Client(), server.URL), t.Context(), &now, key, profiles}
}

// eachStore runs a contract against memory and, when NEXUS_TEST_POSTGRES_URL is set,
// against a migrated PostgreSQL schema that is dropped afterwards.
func eachStore(t *testing.T, contract func(*testing.T, Store)) {
	t.Run("memory", func(t *testing.T) { contract(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if url == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		pool, err := pgxpool.New(t.Context(), url)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		name := pgx.Identifier{"moderation_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")}.Sanitize()
		_, err = pool.Exec(t.Context(), "CREATE SCHEMA "+name)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := pool.Exec(context.Background(), "DROP SCHEMA "+name+" CASCADE")
			require.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(url)
		require.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = name
		isolated, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require.NoError(t, err)
		t.Cleanup(isolated.Close)
		store, err := NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		_, err = NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		contract(t, store)
	})
}

func (f fixture) token(t *testing.T, role, subject string) string {
	t.Helper()
	var token string
	var err error
	if role == "moderator" {
		token, err = SignModeratorToken(f.key, subject, *f.clock, f.clock.Add(time.Hour))
	} else {
		token, err = platform.SignToken(f.key, platform.Claims{Role: role, Subject: subject})
	}
	require.NoError(t, err)
	return token
}

// codeOf is connect.CodeOf with zero for success.
func codeOf(err error) connect.Code {
	if err == nil {
		return 0
	}
	return connect.CodeOf(err)
}

func bearer[T any](msg *T, token string) *connect.Request[T] {
	req := connect.NewRequest(msg)
	if token != "" {
		req.Header().Set("Authorization", "Bearer "+token)
	}
	return req
}

func TestModerationAuthorization(t *testing.T) {
	store := NewMemoryStore()
	f := newFixture(t, store)
	admin := f.token(t, "admin", "admin:alice")
	staff := f.token(t, "moderator", "proxy/edge")
	for _, tt := range []struct {
		name, token, actor string
		code               connect.Code
	}{
		{name: "missing", code: connect.CodeUnauthenticated},
		{name: "tampered", token: "x" + staff, code: connect.CodeUnauthenticated},
		{name: "proxy authority is limited", token: f.token(t, "proxy", "proxy:edge"), code: connect.CodePermissionDenied},
		{name: "server authority is limited", token: f.token(t, "server", "server:lobby"), code: connect.CodePermissionDenied},
		{name: "admin", token: admin},
		{name: "direct moderator", token: f.token(t, "moderator", "alice")},
		{name: "direct admin cannot impersonate a player", token: admin, actor: staff1, code: connect.CodePermissionDenied},
		{name: "delegated moderator", token: staff, actor: staff1},
		{name: "invalid delegated actor", token: staff, actor: "not-a-player", code: connect.CodeInvalidArgument},
	} {
		t.Run(tt.name, func(t *testing.T) {
			res, err := f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
				PlayerUuid: player, Kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN, Reason: "conduct", ActorUuid: tt.actor,
			}, tt.token))
			if tt.code == 0 {
				require.NoError(t, err)
				if tt.actor != "" {
					require.Equal(t, tt.actor, res.Msg.Punishment.IssuedBy)
				}
			} else {
				require.Equal(t, tt.code, connect.CodeOf(err), "%v", err)
			}
		})
	}
	require.Len(t, store.audit, 5)
	require.Contains(t, store.audit, Audit{
		Principal: "moderator:proxy/edge", Actor: staff1, Action: "IssuePunishment", Target: player, Result: "ok", At: *f.clock,
	})
	require.Equal(t, "permission_denied", store.audit[2].Result)
	*f.clock = f.clock.Add(61 * time.Minute)
	_, err := f.client.History(f.ctx, bearer(&v1.HistoryRequest{PlayerUuid: player}, staff))
	require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err))
}

func TestModerationStoreContracts(t *testing.T) { eachStore(t, storeContracts) }

func storeContracts(t *testing.T, store Store) {
	f := newFixture(t, store)
	staff := f.token(t, "moderator", "proxy/edge")
	proxy := f.token(t, "proxy", "proxy:edge")
	lobby := f.token(t, "lobby", "server:lobby")
	admin := f.token(t, "admin", "admin:owner")
	banKind := v1.PunishmentKind_PUNISHMENT_KIND_BAN
	temp := v1.PunishmentKind_PUNISHMENT_KIND_TEMPBAN
	muteKind := v1.PunishmentKind_PUNISHMENT_KIND_MUTE
	kick := v1.PunishmentKind_PUNISHMENT_KIND_KICK

	t.Run("validation", func(t *testing.T) {
		for _, tt := range []struct {
			name     string
			kind     v1.PunishmentKind
			duration *durationpb.Duration
			hash     string
		}{
			{name: "temporary needs duration", kind: temp},
			{name: "temporary must be positive", kind: temp, duration: durationpb.New(-time.Minute)},
			{name: "permanent has no duration", kind: banKind, duration: durationpb.New(time.Minute)},
			{name: "reject raw IP", kind: banKind, hash: "192.0.2.42"},
			{name: "reject non-ban IP sanction", kind: muteKind, hash: digest},
		} {
			t.Run(tt.name, func(t *testing.T) {
				_, err := f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
					PlayerUuid: player, Kind: tt.kind, Reason: "conduct", Duration: tt.duration, IpHash: tt.hash,
				}, staff))
				require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(err))
			})
		}
	})

	var banID string
	t.Run("scope, expiry, and paginated history", func(t *testing.T) {
		for _, tt := range []struct {
			kind     v1.PunishmentKind
			server   string
			duration *durationpb.Duration
		}{{temp, "", durationpb.New(time.Minute)}, {muteKind, "lobby", nil}, {banKind, "uhc", nil}, {kick, "", nil}} {
			res, err := f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
				PlayerUuid: player, Kind: tt.kind, ServerId: tt.server, Duration: tt.duration,
				Reason: "conduct", Evidence: "private evidence", ActorUuid: staff1,
			}, staff))
			require.NoError(t, err)
			if tt.kind == banKind {
				banID = res.Msg.Punishment.Id
			}
		}
		for _, tt := range []struct {
			token, server string
			kinds         []v1.PunishmentKind
			code          connect.Code
		}{
			{proxy, "", []v1.PunishmentKind{banKind, muteKind, temp}, 0},
			{lobby, "", []v1.PunishmentKind{muteKind, temp}, 0},
			{lobby, "uhc", nil, connect.CodePermissionDenied},
		} {
			res, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{
				PlayerUuid: player, ServerId: tt.server,
			}, tt.token))
			if tt.code != 0 {
				require.Equal(t, tt.code, connect.CodeOf(err))
				continue
			}
			require.NoError(t, err)
			var found []v1.PunishmentKind
			for _, p := range res.Msg.Punishments {
				found = append(found, p.Kind)
				require.Empty(t, p.Evidence)
				require.Empty(t, p.IssuedBy)
			}
			require.Equal(t, tt.kinds, found)
		}
		*f.clock = f.clock.Add(time.Minute)
		res, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{PlayerUuid: player}, proxy))
		require.NoError(t, err)
		require.Len(t, res.Msg.Punishments, 2)
		revoked, err := f.client.RevokePunishment(f.ctx, bearer(&v1.RevokePunishmentRequest{
			PlayerUuid: player, Kind: temp, ServerId: "uhc", Reason: "appeal", ActorUuid: staff2,
		}, staff))
		require.NoError(t, err)
		require.Len(t, revoked.Msg.Punishments, 1)
		require.Equal(t, banID, revoked.Msg.Punishments[0].Id)
		require.Equal(t, staff2, revoked.Msg.Punishments[0].RevokedBy)
		_, err = f.client.RevokePunishment(f.ctx, bearer(&v1.RevokePunishmentRequest{PunishmentId: banID, Reason: "again"}, staff))
		require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))

		page, err := f.client.History(f.ctx, bearer(&v1.HistoryRequest{PlayerUuid: player, PageSize: 2}, staff))
		require.NoError(t, err)
		require.Len(t, page.Msg.Punishments, 2)
		require.Equal(t, "private evidence", page.Msg.Punishments[0].Evidence)
		require.Equal(t, "appeal", page.Msg.Punishments[1].RevokeReason)
		next, err := f.client.History(f.ctx, bearer(&v1.HistoryRequest{
			PlayerUuid: player, PageSize: 2, PageToken: page.Msg.NextPageToken,
		}, staff))
		require.NoError(t, err)
		require.Len(t, next.Msg.Punishments, 2)
		require.Empty(t, next.Msg.NextPageToken)
	})

	t.Run("IP association is advisory and can expire", func(t *testing.T) {
		for _, uuid := range []string{player, alt} {
			res, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{
				PlayerUuid: uuid, IpHash: digest, ObserveIp: true,
			}, proxy))
			require.NoError(t, err)
			if uuid == alt {
				require.Empty(t, res.Msg.Punishments)
			}
		}
		_, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{PlayerUuid: player, IpHash: digest}, lobby))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		alts, err := f.client.FindAlts(f.ctx, bearer(&v1.FindAltsRequest{PlayerUuid: player}, admin))
		require.NoError(t, err)
		require.Equal(t, []string{alt}, alts.Msg.PlayerUuids)
		_, err = f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
			PlayerUuid: player, Kind: banKind, Reason: "explicit IP block", IpHash: digest,
		}, staff))
		require.NoError(t, err)
		matched, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{IpHash: digest}, proxy))
		require.NoError(t, err)
		require.Len(t, matched.Msg.Punishments, 1)
		require.True(t, matched.Msg.Punishments[0].MatchesIp)
		*f.clock = f.clock.Add(observationAge + time.Second)
		alts, err = f.client.FindAlts(f.ctx, bearer(&v1.FindAltsRequest{PlayerUuid: player}, admin))
		require.NoError(t, err)
		require.Empty(t, alts.Msg.PlayerUuids)
		// The delegated credential expired when time advanced.
		staff = f.token(t, "moderator", "proxy/edge")
	})

	t.Run("reports are scoped and can be claimed concurrently", func(t *testing.T) {
		req := &v1.CreateReportRequest{ReporterUuid: player, TargetUuid: alt, ServerId: "other",
			Category: v1.ReportCategory_REPORT_CATEGORY_CHAT, Message: "chat spam", ChatContext: []*v1.ModerationChatLine{
				{PlayerUuid: alt, PlayerName: "Alex", Message: "example", At: timestamppb.New(*f.clock)},
			}}
		_, err := f.client.CreateReport(f.ctx, bearer(req, lobby))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		req.ServerId = "lobby"
		created, err := f.client.CreateReport(f.ctx, bearer(req, lobby))
		require.NoError(t, err)
		id := created.Msg.Report.Id

		_, err = f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: id, ActorUuid: staff1, Resolution: "too early"}, staff))
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))

		var group sync.WaitGroup
		type claim struct {
			actor string
			err   error
		}
		results := make(chan claim, 2)
		for _, actor := range []string{staff1, staff2} {
			group.Go(func() {
				_, err := f.client.ClaimReport(f.ctx, bearer(&v1.ClaimReportRequest{ReportId: id, ActorUuid: actor}, staff))
				results <- claim{actor, err}
			})
		}
		group.Wait()
		close(results)
		var winner, loser string
		for result := range results {
			if result.err == nil {
				winner = result.actor
			} else {
				require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(result.err), "%v", result.err)
				loser = result.actor
			}
		}
		require.NotEmpty(t, winner)
		require.NotEmpty(t, loser)
		_, err = f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: id, ActorUuid: loser, Resolution: "wrong actor"}, staff))
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		resolved, err := f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: id, ActorUuid: winner, Resolution: "handled"}, staff))
		require.NoError(t, err)
		require.Equal(t, winner, resolved.Msg.Report.ResolvedBy)
		list, err := f.client.ListReports(f.ctx, bearer(&v1.ListReportsRequest{ReportId: id}, admin))
		require.NoError(t, err)
		require.Len(t, list.Msg.Reports, 1)
		require.True(t, proto.Equal(req.ChatContext[0], list.Msg.Reports[0].ChatContext[0]))

		req.ChatContext, req.Category = nil, v1.ReportCategory_REPORT_CATEGORY_OTHER
		withoutContext, err := f.client.CreateReport(f.ctx, bearer(req, lobby))
		require.NoError(t, err)
		adminResolved, err := f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{
			ReportId: withoutContext.Msg.Report.Id, Resolution: "handled by admin",
		}, admin))
		require.NoError(t, err)
		require.Empty(t, adminResolved.Msg.Report.ChatContext)
		require.Equal(t, v1.ReportState_REPORT_STATE_RESOLVED, adminResolved.Msg.Report.State)
	})

	t.Run("committed events survive failed sends and carry only public fields", func(t *testing.T) {
		unavailable := errors.New("broker unavailable")
		_, err := store.Deliver(f.ctx, func(Event) error { return unavailable })
		require.ErrorIs(t, err, unavailable)
		var subjects []string
		var revoked bool
		for {
			ok, err := store.Deliver(f.ctx, func(event Event) error {
				subjects = append(subjects, event.Subject)
				if event.Subject == SubjectPunishment {
					var payload v1.PunishmentEvent
					require.NoError(t, proto.Unmarshal(event.Data, &payload))
					require.NotEmpty(t, payload.EventId)
					require.Empty(t, payload.Punishment.Evidence)
					require.Empty(t, payload.Punishment.IssuedBy)
					if payload.Punishment.Id == banID && payload.Punishment.RevokedAt != nil {
						revoked = true
					}
				}
				return nil
			})
			require.NoError(t, err)
			if !ok {
				break
			}
		}
		require.Len(t, subjects, 8)
		require.True(t, revoked)
		require.True(t, slices.Contains(subjects, SubjectReport))
	})
}

func TestStaffChatPublishesAndAuditsThroughPublicHandler(t *testing.T) {
	store := NewMemoryStore()
	pub, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	mux := http.NewServeMux()
	mux.Handle(NewHandler(store, pub, nil, profilesOf(map[string][]string{staff1: {"helper"}})))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	client := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)
	request := &v1.SendStaffChatRequest{ActorUuid: staff1, SenderName: "Alex", Message: "private staff comment"}
	now := time.Now()
	token, err := SignModeratorToken(key, "proxy/edge", now, now.Add(time.Hour))
	require.NoError(t, err)
	_, err = client.SendStaffChat(t.Context(), bearer(request, token))
	require.NoError(t, err)
	require.Len(t, store.audit, 1)
	require.Equal(t, "SendStaffChat", store.audit[0].Action)
	require.Equal(t, staff1, store.audit[0].Actor)
	require.Empty(t, store.audit[0].Target)
	ok, err := store.Deliver(t.Context(), func(event Event) error {
		require.Equal(t, SubjectStaffChat, event.Subject)
		var chat v1.StaffChatEvent
		require.NoError(t, proto.Unmarshal(event.Data, &chat))
		require.Equal(t, request.Message, chat.Message)
		require.Equal(t, request.SenderName, chat.SenderName)
		require.NotEmpty(t, chat.EventId)
		require.NotNil(t, chat.SentAt)
		return nil
	})
	require.NoError(t, err)
	require.True(t, ok)
}

func TestSharedIPBanEnforcement(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		f := newFixture(t, store)
		proxy := f.token(t, "proxy", "proxy:edge")
		issue := func(token string) string {
			result, err := f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
				PlayerUuid: player, Kind: v1.PunishmentKind_PUNISHMENT_KIND_BAN, IpHash: digest, Reason: "conduct",
			}, token))
			require.NoError(t, err)
			return result.Msg.Punishment.Id
		}
		check := func(id string, expected ...string) {
			result, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{
				PlayerUuid: id, IpHash: digest, ObserveIp: true,
			}, proxy))
			require.NoError(t, err)
			var ids []string
			for _, p := range result.Msg.Punishments {
				ids = append(ids, p.Id)
			}
			require.ElementsMatch(t, expected, ids)
		}
		f.profiles.set(alt, "admin")
		check(alt) // Already observed when the moderator issues the ban.
		modBan := issue(f.token(t, "moderator", "alice"))
		check(alt)
		check(staff1) // Equal rank, first sighting after issue.
		f.profiles.set(alt)
		check(alt, modBan)
		opBan := issue(f.token(t, "admin", "admin:root"))
		f.profiles.set(alt, "admin")
		check(alt, opBan)
		f.profiles.set(player, "admin")
		check(player, modBan, opBan) // Direct UUID bans remain in force until revoked.
		f.profiles.set(alt, "broken")
		_, err := f.client.GetActivePunishments(f.ctx, bearer(&v1.GetActivePunishmentsRequest{
			PlayerUuid: alt, IpHash: digest,
		}, proxy))
		require.Equal(t, connect.CodeUnavailable, connect.CodeOf(err))
	})
}

func TestStaffHierarchy(t *testing.T) { eachStore(t, hierarchyContracts) }

func hierarchyContracts(t *testing.T, store Store) {
	const (
		moderator = staff1
		admin     = staff2
		peer      = "55555555-5555-4555-8555-555555555555"
		vouched   = "66666666-6666-4666-8666-666666666666"
		unknown   = "77777777-7777-4777-8777-777777777777"
		outage    = "88888888-8888-4888-8888-888888888888"
	)
	f := newFixture(t, store)
	// None of these players is online anywhere: ranks come from stored profile roles.
	f.profiles.set(moderator, "host", "moderator")
	f.profiles.set(admin, "admin", "moderator")
	f.profiles.set(peer, "moderator")
	f.profiles.set(unknown, "missing")
	f.profiles.set(outage, "broken")
	proxy := f.token(t, "moderator", "proxy/edge")
	direct := f.token(t, "moderator", "alice")
	operator := f.token(t, "admin", "admin:root")
	banKind := v1.PunishmentKind_PUNISHMENT_KIND_BAN
	issue := func(token, actor, target string, kind v1.PunishmentKind) (*v1.Punishment, error) {
		res, err := f.client.IssuePunishment(f.ctx, bearer(&v1.IssuePunishmentRequest{
			PlayerUuid: target, ActorUuid: actor, Kind: kind, Reason: "conduct",
		}, token))
		if err != nil {
			return nil, err
		}
		return res.Msg.Punishment, nil
	}

	t.Run("targets", func(t *testing.T) {
		for _, tt := range []struct {
			name, token, actor, target string
			kind                       v1.PunishmentKind
			code                       connect.Code
		}{
			{name: "moderator cannot ban an admin", token: proxy, actor: moderator, target: admin, kind: banKind, code: connect.CodePermissionDenied},
			{name: "moderator cannot kick an admin", token: proxy, actor: moderator, target: admin, kind: v1.PunishmentKind_PUNISHMENT_KIND_KICK, code: connect.CodePermissionDenied},
			{name: "moderator cannot mute a peer", token: proxy, actor: moderator, target: peer, kind: v1.PunishmentKind_PUNISHMENT_KIND_MUTE, code: connect.CodePermissionDenied},
			{name: "moderator cannot punish themselves", token: proxy, actor: moderator, target: moderator, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN, code: connect.CodePermissionDenied},
			{name: "admin cannot ban an admin", token: proxy, actor: admin, target: admin, kind: banKind, code: connect.CodePermissionDenied},
			{name: "proxy console cannot ban a moderator", token: proxy, target: peer, kind: banKind, code: connect.CodePermissionDenied},
			{name: "direct moderator cannot ban a moderator", token: direct, target: peer, kind: banKind, code: connect.CodePermissionDenied},
			{name: "permission-only staff cannot ban a moderator", token: proxy, actor: vouched, target: peer, kind: banKind, code: connect.CodePermissionDenied},
			{name: "permission-only staff cannot even warn a player", token: proxy, actor: vouched, target: player, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN, code: connect.CodePermissionDenied},
			{name: "a player without a profile has no staff powers", token: proxy, actor: unknown, target: player, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN, code: connect.CodePermissionDenied},
			{name: "unavailable target roles fail closed", token: proxy, actor: admin, target: outage, kind: banKind, code: connect.CodeUnavailable},
			{name: "unavailable actor roles fail closed", token: proxy, actor: outage, target: player, kind: banKind, code: connect.CodeUnavailable},
			{name: "moderator warns a player", token: proxy, actor: moderator, target: player, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN},
			{name: "a player without a profile can be punished", token: proxy, actor: moderator, target: unknown, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN},
			{name: "admin kicks a moderator", token: proxy, actor: admin, target: moderator, kind: v1.PunishmentKind_PUNISHMENT_KIND_KICK},
			{name: "operator warns an admin", token: operator, target: admin, kind: v1.PunishmentKind_PUNISHMENT_KIND_WARN},
		} {
			t.Run(tt.name, func(t *testing.T) {
				_, err := issue(tt.token, tt.actor, tt.target, tt.kind)
				require.Equal(t, tt.code, codeOf(err), "%v", err)
			})
		}
	})

	t.Run("revocation", func(t *testing.T) {
		revoke := func(token, actor string, selection *v1.RevokePunishmentRequest) ([]*v1.Punishment, error) {
			request := proto.CloneOf(selection)
			request.ActorUuid, request.Reason = actor, "appeal"
			res, err := f.client.RevokePunishment(f.ctx, bearer(request, token))
			if err != nil {
				return nil, err
			}
			return res.Msg.Punishments, nil
		}
		activeIDs := func(target string) []string {
			found, err := store.Active(f.ctx, target, "", "", *f.clock)
			require.NoError(t, err)
			var ids []string
			for _, p := range found {
				ids = append(ids, p.Id)
			}
			return ids
		}
		byModerator, err := issue(proxy, moderator, player, banKind)
		require.NoError(t, err)
		byAdmin, err := issue(proxy, admin, player, banKind)
		require.NoError(t, err)
		byOperator, err := issue(operator, "", alt, banKind)
		require.NoError(t, err)

		// The admin later loses the role. The ban keeps the rank it was issued with.
		f.profiles.set(admin, "moderator")
		for name, selection := range map[string]*v1.RevokePunishmentRequest{
			"by ID":     {PunishmentId: byAdmin.Id},
			"by player": {PlayerUuid: player, Kind: banKind},
		} {
			for actor, token := range map[string]string{moderator: proxy, vouched: proxy, "": direct} {
				_, err := revoke(token, actor, selection)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%s as %q: %v", name, actor, err)
			}
		}
		// A denied selection lifts nothing, including the ban a moderator issued.
		require.ElementsMatch(t, []string{byModerator.Id, byAdmin.Id}, activeIDs(player))
		_, err = revoke(proxy, admin, &v1.RevokePunishmentRequest{PunishmentId: byAdmin.Id})
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "a demoted admin keeps no admin authority")

		lifted, err := revoke(proxy, peer, &v1.RevokePunishmentRequest{PunishmentId: byModerator.Id})
		require.NoError(t, err, "a moderator can lift a peer's punishment")
		require.Len(t, lifted, 1)
		f.profiles.set(admin, "admin")
		_, err = revoke(proxy, admin, &v1.RevokePunishmentRequest{PunishmentId: byOperator.Id})
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "an admin cannot lift an operator ban")
		lifted, err = revoke(proxy, admin, &v1.RevokePunishmentRequest{PlayerUuid: player, Kind: banKind})
		require.NoError(t, err)
		require.Equal(t, byAdmin.Id, lifted[0].Id)
		require.Empty(t, activeIDs(player))
		lifted, err = revoke(operator, "", &v1.RevokePunishmentRequest{PunishmentId: byOperator.Id})
		require.NoError(t, err)
		require.Len(t, lifted, 1)
		require.Empty(t, activeIDs(alt))
	})
}

func TestReportLimits(t *testing.T) { eachStore(t, reportLimitContracts) }

func reportLimitContracts(t *testing.T, store Store) {
	f := newFixture(t, store)
	lobby := f.token(t, "lobby", "server:lobby")
	survival := f.token(t, "server", "server:survival")
	chat, cheating := v1.ReportCategory_REPORT_CATEGORY_CHAT, v1.ReportCategory_REPORT_CATEGORY_CHEATING
	newPlayer := func() string { return uuid.NewString() }
	file := func(token, reporter, target string, category v1.ReportCategory) error {
		_, err := f.client.CreateReport(f.ctx, bearer(&v1.CreateReportRequest{
			ReporterUuid: reporter, TargetUuid: target, Category: category, Message: "please review",
		}, token))
		return err
	}
	stored := func(reporter string) int {
		found, err := store.Reports(f.ctx, ReportFilter{}, Page{Limit: 100})
		require.NoError(t, err)
		count := 0
		for _, report := range found {
			if report.ReporterUuid == reporter {
				count++
			}
		}
		return count
	}

	t.Run("duplicate window is keyed by reporter, target, server and category", func(t *testing.T) {
		reporter, target := newPlayer(), newPlayer()
		require.NoError(t, file(lobby, reporter, target, chat))
		require.Equal(t, connect.CodeAlreadyExists, connect.CodeOf(file(lobby, reporter, target, chat)))
		require.NoError(t, file(lobby, reporter, target, cheating), "another category")
		require.NoError(t, file(survival, reporter, target, chat), "another server")
		require.NoError(t, file(lobby, newPlayer(), target, chat), "another reporter")
		require.Equal(t, 3, stored(reporter))

		*f.clock = f.clock.Add(testReportPolicy.DuplicateWindow - time.Second)
		require.Equal(t, connect.CodeAlreadyExists, connect.CodeOf(file(lobby, reporter, target, chat)))
		*f.clock = f.clock.Add(time.Second)
		require.NoError(t, file(lobby, reporter, target, chat), "the window has passed")
	})

	t.Run("each reporter has a rolling limit", func(t *testing.T) {
		reporter, other := newPlayer(), newPlayer()
		for range testReportPolicy.Limit {
			require.NoError(t, file(lobby, reporter, newPlayer(), chat))
			*f.clock = f.clock.Add(time.Minute)
		}
		// The limit follows the reporter across servers and targets.
		for _, token := range []string{lobby, survival} {
			require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(file(token, reporter, newPlayer(), cheating)))
		}
		require.NoError(t, file(lobby, other, newPlayer(), chat), "another reporter is unaffected")
		require.Equal(t, testReportPolicy.Limit, stored(reporter))

		// The oldest report leaves the window, freeing exactly one slot.
		*f.clock = f.clock.Add(testReportPolicy.Window - time.Duration(testReportPolicy.Limit)*time.Minute)
		require.NoError(t, file(lobby, reporter, newPlayer(), chat))
		require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(file(lobby, reporter, newPlayer(), chat)))
	})

	t.Run("concurrent submissions cannot exceed either bound", func(t *testing.T) {
		lobby = f.token(t, "lobby", "server:lobby")
		race := func(reporter string, target func() string) map[connect.Code]int {
			var group sync.WaitGroup
			var mu sync.Mutex
			codes := make(map[connect.Code]int)
			for range 12 {
				to := target()
				group.Go(func() {
					code := codeOf(file(lobby, reporter, to, chat))
					mu.Lock()
					defer mu.Unlock()
					codes[code]++
				})
			}
			group.Wait()
			return codes
		}
		reporter, target := newPlayer(), newPlayer()
		require.Equal(t, map[connect.Code]int{0: 1, connect.CodeAlreadyExists: 11}, race(reporter, func() string { return target }))
		require.Equal(t, 1, stored(reporter))

		reporter = newPlayer()
		limit := testReportPolicy.Limit
		require.Equal(t, map[connect.Code]int{0: limit, connect.CodeResourceExhausted: 12 - limit}, race(reporter, newPlayer))
		require.Equal(t, limit, stored(reporter))
	})

	t.Run("a rejected report publishes nothing", func(t *testing.T) {
		for {
			ok, err := store.Deliver(f.ctx, func(Event) error { return nil })
			require.NoError(t, err)
			if !ok {
				break
			}
		}
		reporter, target := newPlayer(), newPlayer()
		require.NoError(t, file(lobby, reporter, target, chat))
		require.Error(t, file(lobby, reporter, target, chat))
		var events int
		for {
			ok, err := store.Deliver(f.ctx, func(Event) error { events++; return nil })
			require.NoError(t, err)
			if !ok {
				break
			}
		}
		require.Equal(t, 1, events)
	})
}

func TestReportPolicyCanBeDisabled(t *testing.T) {
	store := NewMemoryStore()
	pub, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	mux := http.NewServeMux()
	mux.Handle(NewHandler(store, pub, nil, profilesOf(nil), WithReportPolicy(ReportPolicy{})))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	client := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)
	token, err := platform.SignToken(key, platform.Claims{Role: "lobby", Subject: "server:lobby"})
	require.NoError(t, err)
	for range DefaultReportPolicy.Limit + 2 {
		_, err := client.CreateReport(t.Context(), bearer(&v1.CreateReportRequest{
			ReporterUuid: player, TargetUuid: alt, Category: v1.ReportCategory_REPORT_CATEGORY_CHAT, Message: "spam",
		}, token))
		require.NoError(t, err)
	}
}
