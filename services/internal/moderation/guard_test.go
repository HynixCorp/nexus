package moderation

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
)

func TestGuardEvidenceRequiresServerAndRetainsScope(t *testing.T) {
	s := &service{store: NewMemoryStore(), now: time.Now, reports: DefaultReportPolicy}
	ctx := func(role, uid string) context.Context {
		return context.WithValue(t.Context(), identityKey{}, identity{claims: platform.Claims{Role: role, Subject: "server:arena", ServerUID: uid}})
	}
	r := connect.NewRequest(&v1.CreateReportRequest{GuardEvidence: true, TargetUuid: player, Category: v1.ReportCategory_REPORT_CATEGORY_CHEATING, Message: "reach VL=3"})
	for _, c := range []context.Context{ctx("server", ""), ctx("lobby", "uid")} {
		_, err := s.CreateReport(c, r)
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	}
	c := ctx("server", "uid")
	r.Msg.ServerId = "other"
	_, err := s.CreateReport(c, r)
	require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	r.Msg.ServerId = ""
	resp, err := s.CreateReport(c, r)
	require.NoError(t, err)
	require.Equal(t, "[NexusGuard] reach VL=3", resp.Msg.Report.Message)
	require.Equal(t, "arena", resp.Msg.Report.ServerId)
	require.NotEmpty(t, resp.Msg.Report.ReporterUuid)
	_, err = s.CreateReport(c, r)
	require.ErrorIs(t, err, ErrReportDuplicate)
}
