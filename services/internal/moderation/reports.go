package moderation

import (
	"context"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func serverScope(claims platform.Claims, requested string) (string, error) {
	if backend(claims) {
		server := strings.TrimPrefix(claims.Subject, "server:")
		if requested != "" && requested != server {
			return "", rpcError(connect.CodePermissionDenied, "server role is limited to its own scope")
		}
		requested = server
	}
	if requested != "" && !serverPattern.MatchString(requested) {
		return "", invalid("invalid server ID")
	}
	return requested, nil
}

// Guard reports use stable server identities and a separate, fixed limit.
const guardTag = "[NexusGuard]"

var guardReportPolicy = ReportPolicy{Limit: 5, Window: 10 * time.Minute, DuplicateWindow: 30 * time.Minute}

func (s *service) CreateReport(ctx context.Context, req *connect.Request[v1.CreateReportRequest]) (*connect.Response[v1.CreateReportResponse], error) {
	r := req.Msg
	reporterID := r.ReporterUuid
	message := r.Message
	policy := s.reports
	if r.GuardEvidence {
		claims := caller(ctx).claims
		if claims.Role != "server" || claims.ServerUID == "" || s.guardEvidence == nil {
			return nil, rpcError(connect.CodePermissionDenied, "guard evidence requires a current server workload")
		}
		if reporterID != "" || len(r.ChatContext) != 0 || r.Category != v1.ReportCategory_REPORT_CATEGORY_CHEATING {
			return nil, invalid("guard evidence requires a cheating report without player attribution or chat")
		}
		reporterID = uuid.NewSHA1(uuid.NameSpaceURL, []byte("nexus:guard:"+claims.Subject)).String()
		policy = guardReportPolicy
	} else if strings.HasPrefix(strings.ToLower(strings.TrimSpace(message)), strings.ToLower(guardTag)) {
		return nil, invalid("guard evidence uses a reserved report prefix")
	}
	reporter, err := parseID(reporterID)
	if err != nil {
		return nil, err
	}
	target, err := parseID(r.TargetUuid)
	if err != nil {
		return nil, err
	}
	if reporter == target {
		return nil, invalid("a player cannot report themselves")
	}
	server, err := serverScope(caller(ctx).claims, r.ServerId)
	if err != nil {
		return nil, err
	}
	if r.GuardEvidence {
		kind := s.guardEvidence.GuardEvidenceServer(ctx, caller(ctx).claims, target)
		if kind == "" {
			return nil, rpcError(connect.CodePermissionDenied, "guard evidence requires an official workload and a present target")
		}
		message = guardTag + " [" + kind + "] " + message
	}
	if server == "" || r.Category < v1.ReportCategory_REPORT_CATEGORY_CHEATING || r.Category > v1.ReportCategory_REPORT_CATEGORY_OTHER ||
		!validateText(message, 1024, true) || (r.GuardEvidence && strings.TrimSpace(r.Message) == "") || len(r.ChatContext) > 20 {
		return nil, invalid("a server, report category, message of at most 1024 bytes and at most 20 chat lines are required")
	}
	for _, line := range r.ChatContext {
		if _, err := parseID(line.GetPlayerUuid()); err != nil || !validateText(line.GetPlayerName(), 64, true) ||
			!validateText(line.GetMessage(), 1024, false) || line.GetAt().CheckValid() != nil {
			return nil, invalid("invalid report chat line")
		}
	}
	id, err := uuid.NewV7()
	if err != nil {
		return nil, err
	}
	now := s.now().UTC()
	report := &v1.Report{Id: id.String(), ReporterUuid: reporter, TargetUuid: target, ServerId: server,
		Category: r.Category, Message: message, ChatContext: r.ChatContext, CreatedAt: timestamppb.New(now),
		State: v1.ReportState_REPORT_STATE_OPEN}
	err = s.mutate(ctx, now, func(tx Transaction) error {
		if err := tx.InsertReport(ctx, report, policy); err != nil {
			return err
		}
		return enqueue(ctx, tx, SubjectReport, &v1.ReportEvent{
			ReportId: report.Id, TargetUuid: target, ServerId: server, Category: report.Category,
		})
	})
	return connect.NewResponse(&v1.CreateReportResponse{Report: report}), err
}

func (s *service) ListReports(ctx context.Context, req *connect.Request[v1.ListReportsRequest]) (*connect.Response[v1.ListReportsResponse], error) {
	r := req.Msg
	if r.State < 0 || r.State > v1.ReportState_REPORT_STATE_RESOLVED {
		return nil, invalid("invalid report state")
	}
	page, err := pageOptions(r.PageToken, r.PageSize)
	if err != nil {
		return nil, err
	}
	var id string
	if r.ReportId != "" {
		id, err = parseID(r.ReportId)
		if err != nil {
			return nil, err
		}
		if r.PageToken != "" || r.State != 0 || r.TargetUuid != "" || r.ServerId != "" || r.GuardOnly {
			return nil, invalid("report ID cannot be combined with other filters")
		}
	}
	var target string
	if r.TargetUuid != "" {
		target, err = parseID(r.TargetUuid)
		if err != nil {
			return nil, err
		}
	}
	if r.ServerId != "" && !serverPattern.MatchString(r.ServerId) {
		return nil, invalid("invalid server ID")
	}
	found, err := s.store.Reports(ctx, ReportFilter{
		ID: id, Target: target, Server: r.ServerId, State: r.State, GuardOnly: r.GuardOnly,
	}, page)
	if err != nil {
		return nil, err
	}
	if id != "" && len(found) == 0 {
		return nil, ErrNotFound
	}
	found, token := nextPage(found, page)
	return connect.NewResponse(&v1.ListReportsResponse{Reports: found, NextPageToken: token}), nil
}

func (s *service) ClaimReport(ctx context.Context, req *connect.Request[v1.ClaimReportRequest]) (*connect.Response[v1.ClaimReportResponse], error) {
	report, err := s.changeReport(ctx, req.Msg.ReportId, v1.ReportState_REPORT_STATE_CLAIMED, "")
	return connect.NewResponse(&v1.ClaimReportResponse{Report: report}), err
}

func (s *service) ResolveReport(ctx context.Context, req *connect.Request[v1.ResolveReportRequest]) (*connect.Response[v1.ResolveReportResponse], error) {
	if !validateText(req.Msg.Resolution, 1024, true) {
		return nil, invalid("a resolution of at most 1024 bytes is required")
	}
	report, err := s.changeReport(ctx, req.Msg.ReportId, v1.ReportState_REPORT_STATE_RESOLVED, req.Msg.Resolution)
	return connect.NewResponse(&v1.ResolveReportResponse{Report: report}), err
}

func (s *service) changeReport(ctx context.Context, raw string, state v1.ReportState, resolution string) (*v1.Report, error) {
	id, err := parseID(raw)
	if err != nil {
		return nil, err
	}
	now, who := s.now().UTC(), caller(ctx)
	var report *v1.Report
	err = s.mutate(ctx, now, func(tx Transaction) error {
		var err error
		// Admins and operator credentials may resolve a report someone else claimed.
		report, err = tx.ChangeReport(ctx, id, state, who.actor, resolution, s.actorRank(ctx) >= adminRank, now)
		return err
	})
	return report, err
}
