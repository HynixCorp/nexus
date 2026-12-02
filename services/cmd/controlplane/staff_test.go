package main

import (
	"context"
	"crypto/ed25519"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/billing"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/HynixCorp/nexus/services/internal/tournaments"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	testify "github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/durationpb"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
)

const staffTestOrigin = "http://localhost:5173"

type staffTestBus struct{}

func (staffTestBus) Publish(context.Context, string, []byte) error { return nil }
func (staffTestBus) Servers() []cp.LiveServer                      { return nil }
func (staffTestBus) PlayerServer(string) string                    { return "arena-one" }
func (staffTestBus) Ready() bool                                   { return true }

func TestBrowserStaffPanel(t *testing.T) {
	t.Run("memory", func(t *testing.T) { testBrowserStaffPanel(t, nil) })
	t.Run("postgres", func(t *testing.T) {
		dsn := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if dsn == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is unset")
		}
		root, err := pgxpool.New(t.Context(), dsn)
		testify.NoError(t, err)
		t.Cleanup(root.Close)
		schema := "staff_panel_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = root.Exec(t.Context(), "CREATE SCHEMA "+schema)
		testify.NoError(t, err)
		t.Cleanup(func() {
			_, err := root.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			testify.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(dsn)
		testify.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
		testify.NoError(t, err)
		t.Cleanup(pool.Close)
		testBrowserStaffPanel(t, pool)
	})
}

func testBrowserStaffPanel(t *testing.T, pool *pgxpool.Pool) {
	ctx := t.Context()
	var core cp.Store = cp.NewMemoryStore()
	var mod moderation.Store = moderation.NewMemoryStore()
	steps := progression.NewMemoryStore()
	cups := tournaments.NewMemoryStore()
	if pool != nil {
		var err error
		core, err = cp.NewPostgresStore(ctx, pool)
		testify.NoError(t, err)
		mod, err = moderation.NewPostgresStore(ctx, pool)
		testify.NoError(t, err)
		steps, err = progression.NewPostgresStore(ctx, pool)
		testify.NoError(t, err)
		cups, err = tournaments.NewPostgresStore(ctx, pool)
		testify.NoError(t, err)
	}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	cfg := cp.DefaultConfig()
	scheme := runtime.NewScheme()
	testify.NoError(t, api.AddToScheme(scheme))
	fleet := &api.ServerFleet{ObjectMeta: metav1.ObjectMeta{Namespace: cfg.Namespace, Name: "ranked"},
		Spec: api.ServerFleetSpec{TemplateRef: "duels"}, Status: api.ServerFleetStatus{Replicas: 2, ReadyReplicas: 1}}
	catalog := fake.NewClientBuilder().WithScheme(scheme).WithObjects(fleet).Build()
	s, err := cp.NewService(cfg, core, catalog, staffTestBus{}, log)
	testify.NoError(t, err)
	s.EnableBrowserAuth()
	public, private, err := ed25519.GenerateKey(nil)
	testify.NoError(t, err)
	_, webKey, err := ed25519.GenerateKey(nil)
	testify.NoError(t, err)
	auth, err := webauth.New(webauth.Config{Origin: staffTestOrigin, SigningKey: webKey, ServiceKey: public, Store: webauth.NewMemoryStore(), Logger: log})
	testify.NoError(t, err)
	progressConfig, err := progression.LoadConfig("")
	testify.NoError(t, err)
	progress, err := progression.New(ctx, steps, progressConfig, nil)
	testify.NoError(t, err)
	ext := extensions{service: s, moderation: mod, auth: auth, billing: billing.NewService(nil),
		progression:     &progressionExtension{Service: progress},
		tournaments:     tournaments.New(cups, tournaments.DefaultConfig(), tournaments.Dependencies{Roles: s.PlayerRoleIDs}),
		staffHelperMute: time.Hour, moderationOptions: []moderation.Option{moderation.WithHelperMuteLimit(time.Hour)}}
	server := httptest.NewServer(ext.handler(s, public, nil, log))
	t.Cleanup(server.Close)
	staffAPI := nexusv1connect.NewStaffServiceClient(server.Client(), server.URL)
	players := nexusv1connect.NewPlayerServiceClient(server.Client(), server.URL)
	mods := nexusv1connect.NewModerationServiceClient(server.Client(), server.URL)
	ranked := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
	tournamentAPI := nexusv1connect.NewTournamentServiceClient(server.Client(), server.URL)
	adminToken, err := platform.SignToken(private, platform.Claims{Role: "admin", Subject: "admin:fixture"})
	testify.NoError(t, err)
	proxyToken, err := platform.SignToken(private, platform.Claims{Role: "proxy", Subject: "proxy:fixture"})
	testify.NoError(t, err)
	setRoles := func(id string, roles ...string) {
		req := staffBearer(&v1.SetPlayerRolesRequest{Uuid: id, Roles: roles, Reason: "fixture"}, adminToken)
		_, err := players.SetPlayerRoles(ctx, req)
		testify.NoError(t, err)
	}
	authClient := nexusv1connect.NewAuthServiceClient(server.Client(), server.URL)
	login := func(name string, roles ...string) (string, string) {
		id := uuid.NewString()
		if len(roles) != 0 {
			setRoles(id, roles...)
		}
		player := &v1.PlayerRef{Uuid: id, Name: name}
		_, err := players.TouchProfile(ctx, staffBearer(&v1.TouchProfileRequest{Player: player, ProxyId: "fixture"}, proxyToken))
		testify.NoError(t, err)
		link, err := authClient.CreateLinkCode(ctx, staffBearer(&v1.CreateLinkCodeRequest{Player: player}, proxyToken))
		testify.NoError(t, err)
		redemption, err := authClient.RedeemLinkCode(ctx, staffBrowser(&v1.RedeemLinkCodeRequest{Code: link.Msg.Code}, ""))
		testify.NoError(t, err)
		cookies := (&http.Response{Header: redemption.Header()}).Cookies()
		testify.Len(t, cookies, 1)
		return id, cookies[0].Name + "=" + cookies[0].Value
	}

	target, player := login("ValeRunner", "host")
	helperID, helper := login("HelperTest", "helper")
	modID, moderator := login("ModTest", "moderator")
	_, senior := login("SeniorTest", "senior_moderator")
	adminID, admin := login("AdminTest", "admin")
	_, err = staffAPI.LookupStaffPlayer(ctx, staffBrowser(&v1.LookupStaffPlayerRequest{Query: target}, player))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	crossSite := staffBrowser(&v1.LookupStaffPlayerRequest{Query: target}, admin)
	crossSite.Header().Set("Origin", "https://elsewhere.test")
	_, err = staffAPI.LookupStaffPlayer(ctx, crossSite)
	testify.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), "%v", err)
	lookup, err := staffAPI.LookupStaffPlayer(ctx, staffBrowser(&v1.LookupStaffPlayerRequest{Query: "valerunner"}, helper))
	testify.NoError(t, err)
	testify.Equal(t, target, lookup.Msg.Profile.Uuid)
	testify.Equal(t, int64(3600), lookup.Msg.HelperMuteMaxSeconds)
	testify.False(t, lookup.Msg.PresenceAvailable)
	lookup, err = staffAPI.LookupStaffPlayer(ctx, staffBrowser(&v1.LookupStaffPlayerRequest{Query: target}, moderator))
	testify.NoError(t, err)
	testify.Equal(t, "arena-one", lookup.Msg.CurrentServerId)

	_, err = staffAPI.GetStaffOverview(ctx, staffBrowser(&v1.GetStaffOverviewRequest{}, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	overview, err := staffAPI.GetStaffOverview(ctx, staffBrowser(&v1.GetStaffOverviewRequest{}, admin))
	testify.NoError(t, err)
	testify.Equal(t, int32(1), overview.Msg.Fleets[0].Ready)

	issued := &v1.IssuePunishmentRequest{PlayerUuid: target, Kind: v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE,
		Duration: durationpb.New(2 * time.Hour), Reason: "conduct"}
	_, err = mods.IssuePunishment(ctx, staffBrowser(issued, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	issued.Duration = durationpb.New(time.Hour)
	issued.ActorUuid = adminID
	_, err = mods.IssuePunishment(ctx, staffBrowser(issued, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	issued.ActorUuid = ""
	punishment, err := mods.IssuePunishment(ctx, staffBrowser(issued, helper))
	testify.NoError(t, err)
	testify.Equal(t, helperID, punishment.Msg.Punishment.IssuedBy)
	id := punishment.Msg.Punishment.Id
	until := timestamppb.New(time.Now().Add(3 * time.Hour).Truncate(time.Second))
	extension := &v1.ExtendPunishmentRequest{PunishmentId: id, ExpiresAt: until, Reason: "Repeated offense"}
	_, err = mods.ExtendPunishment(ctx, staffBrowser(extension, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	for range 2 {
		extended, err := mods.ExtendPunishment(ctx, staffBrowser(extension, moderator))
		testify.NoError(t, err)
		testify.Equal(t, until.AsTime(), extended.Msg.Punishment.ExpiresAt.AsTime())
	}
	_, err = mods.FindAlts(ctx, staffBrowser(&v1.FindAltsRequest{PlayerUuid: target}, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = mods.History(ctx, staffBrowser(&v1.HistoryRequest{PlayerUuid: target}, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	history, err := mods.History(ctx, staffBrowser(&v1.HistoryRequest{PlayerUuid: target}, moderator))
	testify.NoError(t, err)
	testify.Equal(t, int32(20), history.Msg.Punishments[0].IssuerRank)
	_, err = mods.RevokePunishment(ctx, staffBrowser(&v1.RevokePunishmentRequest{PunishmentId: id, Reason: "appeal"}, moderator))
	testify.NoError(t, err)

	issued.Kind, issued.IpHash = v1.PunishmentKind_PUNISHMENT_KIND_TEMPBAN, strings.Repeat("a", 64)
	_, err = mods.IssuePunishment(ctx, staffBrowser(issued, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	linked, err := mods.IssuePunishment(ctx, staffBrowser(issued, senior))
	testify.NoError(t, err)
	extension.PunishmentId = linked.Msg.Punishment.Id
	_, err = mods.ExtendPunishment(ctx, staffBrowser(extension, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = mods.ExtendPunishment(ctx, staffBrowser(extension, senior))
	testify.NoError(t, err)

	reportID, err := uuid.NewV7()
	testify.NoError(t, err)
	report := &v1.Report{Id: reportID.String(), ReporterUuid: adminID, TargetUuid: target, ServerId: "arena-one",
		Category: v1.ReportCategory_REPORT_CATEGORY_CHEATING, State: v1.ReportState_REPORT_STATE_OPEN,
		Message: "[NexusGuard] reach above compensated limit", CreatedAt: timestamppb.Now()}
	err = mod.Transact(ctx, func(tx moderation.Transaction) error { return tx.InsertReport(ctx, report, moderation.ReportPolicy{}) })
	testify.NoError(t, err)
	filter := &v1.ListReportsRequest{TargetUuid: target, ServerId: "arena-one", GuardOnly: true}
	list, err := mods.ListReports(ctx, staffBrowser(filter, helper))
	testify.NoError(t, err)
	testify.Len(t, list.Msg.Reports, 1)
	claim := &v1.ClaimReportRequest{ReportId: report.Id}
	_, err = mods.ClaimReport(ctx, staffBrowser(claim, player))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = mods.ClaimReport(ctx, staffBrowser(claim, helper))
	testify.NoError(t, err)
	note := &v1.AddReportNoteRequest{ReportId: report.Id, Message: "Reviewing recording"}
	_, err = mods.AddReportNote(ctx, staffBrowser(note, moderator))
	testify.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err), "%v", err)
	noted, err := mods.AddReportNote(ctx, staffBrowser(note, helper))
	testify.NoError(t, err)
	testify.Equal(t, helperID, noted.Msg.Report.Notes[0].Actor)
	resolution := &v1.ResolveReportRequest{ReportId: report.Id, Resolution: "Reviewed"}
	_, err = mods.ResolveReport(ctx, staffBrowser(resolution, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = mods.ResolveReport(ctx, staffBrowser(resolution, moderator))
	testify.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err), "%v", err)
	resolved, err := mods.ResolveReport(ctx, staffBrowser(resolution, admin))
	testify.NoError(t, err)
	testify.Equal(t, adminID, resolved.Msg.Report.ResolvedBy)
	testify.Equal(t, note.Message, resolved.Msg.Report.Notes[0].Message)

	winner := &v1.PlayerRef{Uuid: target, Name: "ValeRunner"}
	opponent := &v1.PlayerRef{Uuid: helperID, Name: "HelperTest"}
	event := &v1.MatchResultEvent{ServerId: "arena-one", At: timestamppb.Now(), Result: &v1.MatchResult{
		ResultId: "held-match", GameType: "duels", Mode: "ranked", DurationSeconds: 100, ReviewParticipantUuid: target,
		Winners: []*v1.PlayerRef{winner}, Participants: []*v1.PlayerRef{winner, opponent},
	}}
	testify.NoError(t, progress.Ingest(ctx, event, true))
	_, err = ranked.ListRankedReviews(ctx, staffBrowser(&v1.ListRankedReviewsRequest{}, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = ranked.ListRankedReviews(ctx, staffBrowser(&v1.ListRankedReviewsRequest{PlayerUuid: target}, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	holds, err := ranked.ListRankedReviews(ctx, staffBrowser(&v1.ListRankedReviewsRequest{PlayerUuid: helperID}, moderator))
	testify.NoError(t, err)
	testify.Len(t, holds.Msg.Holds, 1)
	review := &v1.ReviewRankedResultRequest{ServerId: "arena-one", ResultId: "held-match", Decision: "confirm", Reason: "Verified evidence"}
	_, err = ranked.ReviewRankedResult(ctx, staffBrowser(review, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = ranked.ReviewRankedResult(ctx, staffBrowser(review, admin))
	testify.NoError(t, err)

	ownerID, owner := login("OwnerTest", "owner")
	// Fetch the participant's live rank even when they are not the flagged player.
	peerID, _ := login("PeerAdmin", "moderator")
	setRoles(peerID, "admin")
	adminPlayer := &v1.PlayerRef{Uuid: adminID, Name: "AdminTest"}
	peerAdmin := &v1.PlayerRef{Uuid: peerID, Name: "PeerAdmin"}
	ownerPlayer := &v1.PlayerRef{Uuid: ownerID, Name: "OwnerTest"}
	for _, tc := range []struct {
		name, decision, cookie string
		first, second          *v1.PlayerRef
		credential             string
		denied                 bool
	}{
		{name: "flagged admin cannot clear", decision: "clear", cookie: admin, first: adminPlayer, second: winner, denied: true},
		{name: "opposing admin cannot confirm", decision: "confirm", cookie: admin, first: winner, second: adminPlayer, denied: true},
		{name: "admin cannot confirm peer hold", decision: "confirm", cookie: admin, first: winner, second: peerAdmin, denied: true},
		{name: "admin cannot confirm owner hold", decision: "confirm", cookie: admin, first: winner, second: ownerPlayer, denied: true},
		{name: "admin can clear owner hold", decision: "clear", cookie: admin, first: winner, second: ownerPlayer},
		{name: "owner can confirm admin hold", decision: "confirm", cookie: owner, first: winner, second: peerAdmin},
		{name: "operator can confirm owner hold", decision: "confirm", credential: adminToken, first: winner, second: ownerPlayer},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resultID := strings.ReplaceAll(tc.name, " ", "-")
			testify.NoError(t, progress.Ingest(ctx, &v1.MatchResultEvent{ServerId: "arena-one", At: timestamppb.Now(),
				Result: &v1.MatchResult{
					ResultId: resultID, GameType: "duels", Mode: "ranked", DurationSeconds: 100, ReviewParticipantUuid: tc.first.Uuid,
					Winners: []*v1.PlayerRef{tc.first}, Participants: []*v1.PlayerRef{tc.first, tc.second},
				},
			}, true))
			body := &v1.ReviewRankedResultRequest{ServerId: "arena-one", ResultId: resultID, Decision: tc.decision, Reason: "Reviewed"}
			request := staffBrowser(body, tc.cookie)
			if tc.credential != "" {
				request = staffBearer(body, tc.credential)
			}
			_, err := ranked.ReviewRankedResult(ctx, request)
			if tc.denied {
				testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
				// A denied review leaves the hold available for an operator.
				_, err = ranked.ReviewRankedResult(ctx, staffBearer(body, adminToken))
			}
			testify.NoError(t, err)
		})
	}

	_, err = tournamentAPI.PutSeasonalEvent(ctx, staffBearer(&v1.PutSeasonalEventRequest{Rules: &v1.SeasonalEventRules{
		Id: "test-event", Name: "Test event", Description: "Staff audit fixture", StartsAt: timestamppb.New(time.Now().Add(time.Hour)),
		EndsAt: timestamppb.New(time.Now().Add(2 * time.Hour)), XpMultiplier: 1,
	}}, adminToken))
	testify.NoError(t, err)
	for _, tc := range []struct {
		source                v1.StaffAuditSource
		actor, action, target string
	}{
		{v1.StaffAuditSource_STAFF_AUDIT_SOURCE_MODERATION, modID, "ExtendPunishment", id},
		{v1.StaffAuditSource_STAFF_AUDIT_SOURCE_ROLES, "admin:fixture", "SetPlayerRoles", modID},
		{v1.StaffAuditSource_STAFF_AUDIT_SOURCE_TOURNAMENTS, "admin:fixture", "", "test-event"},
		{v1.StaffAuditSource_STAFF_AUDIT_SOURCE_RANKED_REVIEWS, "player:" + adminID, "confirm", "held-match"},
	} {
		audit, err := staffAPI.ListStaffAudit(ctx, staffBrowser(&v1.ListStaffAuditRequest{
			Source: tc.source, Actor: tc.actor, Action: tc.action, Target: tc.target,
		}, admin))
		testify.NoError(t, err)
		testify.Len(t, audit.Msg.Entries, 1, "%s", tc.source)
	}
	console := &v1.ListStaffAuditRequest{Source: v1.StaffAuditSource_STAFF_AUDIT_SOURCE_HOSTING_CONSOLE}
	_, err = staffAPI.ListStaffAudit(ctx, staffBrowser(console, moderator))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
	_, err = staffAPI.ListStaffAudit(ctx, staffBrowser(console, admin))
	testify.NoError(t, err)
	setRoles(helperID, "host")
	_, err = mods.ListReports(ctx, staffBrowser(filter, helper))
	testify.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), "%v", err)
}

func staffBearer[T any](message *T, token string) *connect.Request[T] {
	req := connect.NewRequest(message)
	req.Header().Set("Authorization", "Bearer "+token)
	return req
}

func staffBrowser[T any](message *T, cookie string) *connect.Request[T] {
	req := connect.NewRequest(message)
	req.Header().Set("Origin", staffTestOrigin)
	if cookie != "" {
		req.Header().Set("Cookie", cookie)
	}
	return req
}
