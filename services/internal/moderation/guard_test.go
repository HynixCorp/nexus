package moderation

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"github.com/stretchr/testify/require"
)

type officialGuardAccess struct{}

func (officialGuardAccess) GuardEvidenceServer(_ context.Context, claims platform.Claims, target string) string {
	if claims.Subject == "server:hosted" || target == staff1 {
		return ""
	}
	return "Minigame"
}

func TestGuardEvidenceRequiresOfficialWorkloadAndRateLimitsEachServer(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := &service{store: store, now: time.Now, guardEvidence: officialGuardAccess{}}
		ctx := func(role, server, uid string) context.Context {
			return context.WithValue(t.Context(), identityKey{}, identity{claims: platform.Claims{Role: role, Subject: "server:" + server, ServerUID: uid}})
		}
		r := connect.NewRequest(&v1.CreateReportRequest{GuardEvidence: true, TargetUuid: player, Category: v1.ReportCategory_REPORT_CATEGORY_CHEATING, Message: "reach VL=3"})
		for _, c := range []context.Context{ctx("server", "arena", ""), ctx("lobby", "lobby", "uid"), ctx("server", "hosted", "uid")} {
			_, err := s.CreateReport(c, r)
			require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		}
		c := ctx("server", "arena", "uid")
		r.Msg.TargetUuid = staff1
		_, err := s.CreateReport(c, r)
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		r.Msg.TargetUuid, r.Msg.ServerId = player, "other"
		_, err = s.CreateReport(c, r)
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		r.Msg.ServerId = ""
		resp, err := s.CreateReport(c, r)
		require.NoError(t, err)
		require.Equal(t, "[NexusGuard] [Minigame] reach VL=3", resp.Msg.Report.Message)
		require.Equal(t, "arena", resp.Msg.Report.ServerId)
		require.NotEmpty(t, resp.Msg.Report.ReporterUuid)
		_, err = s.CreateReport(c, r)
		require.ErrorIs(t, err, ErrReportDuplicate)
		for range guardReportPolicy.Limit - 1 {
			r.Msg.TargetUuid = uuid.NewString()
			_, err = s.CreateReport(c, r)
			require.NoError(t, err)
		}
		r.Msg.TargetUuid = uuid.NewString()
		_, err = s.CreateReport(ctx("server", "arena", "replacement"), r)
		require.ErrorIs(t, err, ErrReportLimited)
		_, err = s.CreateReport(ctx("server", "other", "uid"), r)
		require.NoError(t, err)
	})
}
