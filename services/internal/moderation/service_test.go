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
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/InfinityZ25/nexus/services/internal/platform"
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

type fixture struct {
	client nexusv1connect.ModerationServiceClient
	ctx    context.Context
	clock  *time.Time
	key    ed25519.PrivateKey
}

func newFixture(t *testing.T, store Store) fixture {
	t.Helper()
	pub, key, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	now := time.Now().UTC().Truncate(time.Second)
	svc := &service{store: store, now: func() time.Time { return now }, log: slog.Default()}
	mux := http.NewServeMux()
	mux.Handle(nexusv1connect.NewModerationServiceHandler(svc, connect.WithInterceptors(svc.authorize(pub))))
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	return fixture{nexusv1connect.NewModerationServiceClient(server.Client(), server.URL), t.Context(), &now, key}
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

func TestModerationStoreContracts(t *testing.T) {
	t.Run("memory", func(t *testing.T) { storeContracts(t, NewMemoryStore()) })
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
		storeContracts(t, store)
	})
}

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

		req.ChatContext = nil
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
	mux.Handle(NewHandler(store, pub, nil))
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
