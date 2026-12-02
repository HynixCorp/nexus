package moderation

import (
	"context"
	"io/fs"
	"os"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/durationpb"
)

const (
	helperID = "a1a1a1a1-a1a1-4a1a-8a1a-a1a1a1a1a1a1"
	seniorID = "b2b2b2b2-b2b2-4b2b-8b2b-b2b2b2b2b2b2"
	hostID   = "c3c3c3c3-c3c3-4c3c-8c3c-c3c3c3c3c3c3"
	ownerID  = "d4d4d4d4-d4d4-4d4d-8d4d-d4d4d4d4d4d4"
)

// TestStaffPlayerRequirements runs each staff RPC as players of every rank
// through the trusted proxy. Only profile roles grant authority, and helpers
// are limited on the server, whatever the proxy's permission plugin allows.
func TestStaffPlayerRequirements(t *testing.T) { eachStore(t, staffPlayerContracts) }

func staffPlayerContracts(t *testing.T, store Store) {
	f := newFixture(t, store)
	f.profiles.set(helperID, "helper", "host")
	f.profiles.set(seniorID, "senior_moderator")
	f.profiles.set(hostID, "host", "media", "builder")
	f.profiles.set(ownerID, "owner")
	proxy := f.token(t, "moderator", "proxy/edge")
	lobby := f.token(t, "lobby", "server:lobby")
	report, err := f.client.CreateReport(f.ctx, bearer(&v1.CreateReportRequest{
		ReporterUuid: player, TargetUuid: alt, ServerId: "lobby", Category: v1.ReportCategory_REPORT_CATEGORY_CHAT, Message: "spam",
	}, lobby))
	require.NoError(t, err)
	reportID := report.Msg.Report.Id

	issue := func(kind v1.PunishmentKind, duration time.Duration, hash string) func(string) error {
		return func(actor string) error {
			request := &v1.IssuePunishmentRequest{PlayerUuid: player, ActorUuid: actor, Kind: kind, Reason: "conduct", IpHash: hash}
			if duration > 0 {
				request.Duration = durationpb.New(duration)
			}
			_, err := f.client.IssuePunishment(f.ctx, bearer(request, proxy))
			return err
		}
	}
	actions := map[string]func(actor string) error{
		"warn":          issue(v1.PunishmentKind_PUNISHMENT_KIND_WARN, 0, ""),
		"kick":          issue(v1.PunishmentKind_PUNISHMENT_KIND_KICK, 0, ""),
		"tempmute 24h":  issue(v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE, 24*time.Hour, ""),
		"tempmute 25h":  issue(v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE, 25*time.Hour, ""),
		"mute":          issue(v1.PunishmentKind_PUNISHMENT_KIND_MUTE, 0, ""),
		"tempban":       issue(v1.PunishmentKind_PUNISHMENT_KIND_TEMPBAN, time.Hour, ""),
		"ban":           issue(v1.PunishmentKind_PUNISHMENT_KIND_BAN, 0, ""),
		"ban by digest": issue(v1.PunishmentKind_PUNISHMENT_KIND_BAN, 0, digest),
		"history": func(actor string) error {
			_, err := f.client.History(f.ctx, bearer(&v1.HistoryRequest{PlayerUuid: player, ActorUuid: actor}, proxy))
			return err
		},
		"alts": func(actor string) error {
			_, err := f.client.FindAlts(f.ctx, bearer(&v1.FindAltsRequest{PlayerUuid: player, ActorUuid: actor}, proxy))
			return err
		},
		"list reports": func(actor string) error {
			_, err := f.client.ListReports(f.ctx, bearer(&v1.ListReportsRequest{ActorUuid: actor}, proxy))
			return err
		},
		"staff chat": func(actor string) error {
			_, err := f.client.SendStaffChat(f.ctx, bearer(&v1.SendStaffChatRequest{ActorUuid: actor, SenderName: "Staff", Message: "hi"}, proxy))
			return err
		},
		"revoke": func(actor string) error {
			_, err := f.client.RevokePunishment(f.ctx, bearer(&v1.RevokePunishmentRequest{
				PlayerUuid: alt, Kind: v1.PunishmentKind_PUNISHMENT_KIND_BAN, Reason: "appeal", ActorUuid: actor,
			}, proxy))
			if connect.CodeOf(err) == connect.CodeNotFound {
				return nil // Authorized: there was simply nothing to lift.
			}
			return err
		},
		"resolve unclaimed report": func(actor string) error {
			_, err := f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: reportID, ActorUuid: actor, Resolution: "x"}, proxy))
			if connect.CodeOf(err) == connect.CodeFailedPrecondition {
				return nil // Authorized, but the report is not claimed by this actor.
			}
			return err
		},
	}
	helperMay := []string{"warn", "kick", "tempmute 24h", "list reports", "staff chat"}
	moderatorMay := append([]string{"tempmute 25h", "mute", "tempban", "ban", "history", "alts", "revoke", "resolve unclaimed report"}, helperMay...)
	seniorMay := append([]string{"ban by digest"}, moderatorMay...)
	for _, tt := range []struct {
		name    string
		actor   string
		allowed []string
	}{
		{name: "no profile roles", actor: "66666666-6666-4666-8666-666666666666"},
		{name: "display roles only", actor: hostID},
		{name: "helper", actor: helperID, allowed: helperMay},
		{name: "moderator", actor: staff1, allowed: moderatorMay},
		{name: "senior moderator", actor: seniorID, allowed: seniorMay},
		{name: "owner", actor: ownerID, allowed: seniorMay},
	} {
		t.Run(tt.name, func(t *testing.T) {
			for action, run := range actions {
				err := run(tt.actor)
				want := connect.CodePermissionDenied
				for _, allowed := range tt.allowed {
					if allowed == action {
						want = 0
					}
				}
				require.Equal(t, want, codeOf(err), "%s: %v", action, err)
				if want != 0 && tt.allowed == nil {
					require.Contains(t, err.Error(), "staff role is required")
				}
			}
		})
	}

	t.Run("helpers claim reports but only moderators resolve them", func(t *testing.T) {
		// The owner's run above resolved the first report: admins may resolve unclaimed reports.
		report, err := f.client.CreateReport(f.ctx, bearer(&v1.CreateReportRequest{
			ReporterUuid: alt, TargetUuid: player, ServerId: "lobby", Category: v1.ReportCategory_REPORT_CATEGORY_OTHER, Message: "grief",
		}, lobby))
		require.NoError(t, err)
		reportID := report.Msg.Report.Id
		_, err = f.client.ClaimReport(f.ctx, bearer(&v1.ClaimReportRequest{ReportId: reportID, ActorUuid: helperID}, proxy))
		require.NoError(t, err)
		_, err = f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: reportID, ActorUuid: helperID, Resolution: "x"}, proxy))
		require.Equal(t, connect.CodePermissionDenied, codeOf(err))
		resolved, err := f.client.ResolveReport(f.ctx, bearer(&v1.ResolveReportRequest{ReportId: reportID, ActorUuid: ownerID, Resolution: "x"}, proxy))
		require.NoError(t, err, "an admin-ranked player resolves a report someone else claimed")
		require.Equal(t, ownerID, resolved.Msg.Report.ResolvedBy)
	})

	t.Run("the helper limit message names the configured bound", func(t *testing.T) {
		err := actions["tempmute 25h"](helperID)
		require.ErrorContains(t, err, "helpers can mute for at most 24h0m0s")
	})

	t.Run("direct credentials keep their access", func(t *testing.T) {
		direct := f.token(t, "moderator", "alice")
		for _, request := range []*v1.IssuePunishmentRequest{
			{PlayerUuid: alt, Kind: v1.PunishmentKind_PUNISHMENT_KIND_BAN, Reason: "conduct", IpHash: digest},
			{PlayerUuid: alt, Kind: v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE, Duration: durationpb.New(72 * time.Hour), Reason: "conduct"},
		} {
			_, err := f.client.IssuePunishment(f.ctx, bearer(request, direct))
			require.NoError(t, err)
		}
		// The proxy console acts as a moderator without an actor.
		_, err := f.client.History(f.ctx, bearer(&v1.HistoryRequest{PlayerUuid: player}, proxy))
		require.NoError(t, err)
	})

	t.Run("denials are audited with the acting player", func(t *testing.T) {
		if memory, ok := store.(*MemoryStore); ok {
			var denied int
			for _, entry := range memory.audit {
				if entry.Actor == hostID && entry.Result == "permission_denied" {
					denied++
				}
			}
			require.Equal(t, len(actions), denied)
		}
	})
}

func TestHelperMuteLimitIsConfigurable(t *testing.T) {
	s := &service{helperMute: DefaultHelperMuteLimit}
	WithHelperMuteLimit(2 * time.Hour)(s)
	tempmute := func(d time.Duration) *v1.IssuePunishmentRequest {
		return &v1.IssuePunishmentRequest{Kind: v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE, Duration: durationpb.New(d)}
	}
	require.Equal(t, helperRank, s.requirementFor(tempmute(2*time.Hour)).rank)
	require.Equal(t, moderatorRank, s.requirementFor(tempmute(2*time.Hour+time.Second)).rank)
	WithHelperMuteLimit(0)(s)
	require.Equal(t, 2*time.Hour, s.helperMute, "a zero limit keeps the previous value")
	require.Equal(t, moderatorRank, s.requirementFor(&v1.CreateReportRequest{}).rank, "unlisted requests need a moderator")
}

// TestIssuerRankMigration applies the moderation schema up to the punishment
// rank column, stores rows with the earlier 1/2/3 ranks, then applies the
// remap and checks that every row keeps the authority it was issued with.
func TestIssuerRankMigration(t *testing.T) {
	url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
	if url == "" {
		t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
	}
	ctx := t.Context()
	pool, err := pgxpool.New(ctx, url)
	require.NoError(t, err)
	t.Cleanup(pool.Close)
	schema := pgx.Identifier{"moderation_rank_" + strings.ReplaceAll(uuid.NewString(), "-", "")}.Sanitize()
	_, err = pool.Exec(ctx, "CREATE SCHEMA "+schema)
	require.NoError(t, err)
	t.Cleanup(func() {
		_, err := pool.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
		require.NoError(t, err)
	})
	cfg, err := pgxpool.ParseConfig(url)
	require.NoError(t, err)
	cfg.ConnConfig.RuntimeParams["search_path"] = schema
	isolated, err := pgxpool.NewWithConfig(ctx, cfg)
	require.NoError(t, err)
	t.Cleanup(isolated.Close)
	files, err := fs.Sub(Migrations, "migrations")
	require.NoError(t, err)
	db := stdlib.OpenDBFromPool(isolated)
	t.Cleanup(func() { _ = db.Close() })
	provider, err := goose.NewProvider(goose.DialectPostgres, db, files, goose.WithTableName("goose_moderation_version"))
	require.NoError(t, err)
	_, err = provider.UpTo(ctx, 4)
	require.NoError(t, err)

	issued := map[string]int16{"moderator:alice": 1, "admin:root": 3, "33333333-3333-4333-8333-333333333333": 2}
	ids := map[string]string{}
	for issuer, old := range issued {
		id := uuid.NewString()
		ids[issuer] = id
		_, err := isolated.Exec(ctx, `INSERT INTO moderation_punishments
			(id, player_uuid, kind, server_id, reason, evidence, issued_by, issued_at, issuer_rank)
			VALUES ($1, $2, 1, '', 'conduct', '', $3, now(), $4)`, id, player, issuer, old)
		require.NoError(t, err)
	}
	_, err = provider.Up(ctx)
	require.NoError(t, err)

	want := map[string]rank{"moderator:alice": moderatorRank, "admin:root": operatorRank, "33333333-3333-4333-8333-333333333333": adminRank}
	for issuer, id := range ids {
		var stored int16
		require.NoError(t, isolated.QueryRow(ctx, "SELECT issuer_rank FROM moderation_punishments WHERE id = $1", id).Scan(&stored))
		require.Equal(t, want[issuer], rank(stored), issuer)
	}
	// The remapped rows still enforce revocation through the store.
	store := &PostgresStore{pool: isolated}
	err = store.Transact(ctx, func(tx Transaction) error {
		_, err := tx.Revoke(ctx, Selection{ID: ids["admin:root"]}, "x", "appeal", time.Now(), adminRank)
		return err
	})
	require.ErrorContains(t, err, higherIssuer().Error())
	// New ranks between the old ones are accepted, and the down migration restores the old scale.
	_, err = isolated.Exec(ctx, `INSERT INTO moderation_punishments
		(id, player_uuid, kind, server_id, reason, evidence, issued_by, issued_at, issuer_rank)
		VALUES ($1, $2, 6, '', 'conduct', '', 'helper', now(), $3)`, uuid.NewString(), player, int16(helperRank))
	require.NoError(t, err)
	_, err = provider.DownTo(ctx, 4)
	require.NoError(t, err)
	var oldOperator int16
	require.NoError(t, isolated.QueryRow(ctx, "SELECT issuer_rank FROM moderation_punishments WHERE id = $1", ids["admin:root"]).Scan(&oldOperator))
	require.Equal(t, int16(3), oldOperator)
}
