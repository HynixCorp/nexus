package moderation

import (
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	// SubjectPunishment carries enforcement updates to proxies and game servers.
	SubjectPunishment = "nexus.moderation.punishment"
	// SubjectReport carries new report notifications without private context.
	SubjectReport = "nexus.moderation.report"
	// SubjectStaffChat carries audited staff messages to proxies.
	SubjectStaffChat = "nexus.moderation.staff-chat"
	observationAge   = 30 * 24 * time.Hour
	maxAlts          = 100
)

var (
	serverPattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$`)
	hashPattern   = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

type service struct {
	profiles      ProfileReader
	guardEvidence GuardEvidenceAccess
	workloads     WorkloadAccess
	store         Store
	reports       ReportPolicy
	helperMute    time.Duration
	now           func() time.Time
	log           *slog.Logger
}

// Option adjusts the moderation handler.
type Option func(*service)

// GuardEvidenceAccess resolves a current official workload and verifies target presence.
// It returns the server kind, or an empty string when evidence is unauthorized.
type GuardEvidenceAccess interface {
	GuardEvidenceServer(context.Context, platform.Claims, string) string
}

// WorkloadAccess checks the live server and its authorization for an allowed backend RPC.
type WorkloadAccess interface {
	AuthorizeModerationWorkload(context.Context, platform.Claims, string) error
}

// WithReportPolicy replaces DefaultReportPolicy.
func WithReportPolicy(policy ReportPolicy) Option {
	return func(s *service) { s.reports = policy }
}

// NewHandler returns the authenticated ModerationService mount path and handler.
// Profiles supplies durable player roles for the staff hierarchy; the control-plane
// service implements it. Run RunEvents with the same store to publish the durable outbox.
func NewHandler(store Store, key ed25519.PublicKey, log *slog.Logger, profiles ProfileReader, options ...Option) (string, http.Handler) {
	if log == nil {
		log = slog.Default()
	}
	s := &service{profiles: profiles, store: store, reports: DefaultReportPolicy, helperMute: DefaultHelperMuteLimit, now: time.Now, log: log}
	s.guardEvidence, _ = profiles.(GuardEvidenceAccess)
	s.workloads, _ = profiles.(WorkloadAccess)
	for _, option := range options {
		option(s)
	}
	return nexusv1connect.NewModerationServiceHandler(s,
		connect.WithReadMaxBytes(64<<10), connect.WithInterceptors(s.authorize(key)))
}

type identityKey struct{}
type identity struct {
	claims                        platform.Claims
	actor, action, target, detail string
	// rank is the profile rank of a staff player the trusted proxy acts for.
	rank rank
}

// delegatedPlayer reports whether a trusted proxy supplied the acting staff player.
func (id identity) delegatedPlayer() bool {
	return id.claims.Role == "player" || id.actor != id.claims.Subject
}

func caller(ctx context.Context) identity { return ctx.Value(identityKey{}).(identity) }

func (s *service) authorize(key ed25519.PublicKey) connect.UnaryInterceptorFunc {
	return func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			fields := strings.Fields(req.Header().Get("Authorization"))
			now := s.now()
			var claims platform.Claims
			var err error
			session := webauth.Session(ctx)
			browser := req.Header().Get("Authorization") == "" && session.GetPlayer().GetUuid() != ""
			if browser {
				claims = platform.Claims{Role: "player", Subject: "player:" + session.GetPlayer().GetUuid()}
			} else {
				if len(fields) != 2 || !strings.EqualFold(fields[0], "Bearer") {
					return nil, rpcError(connect.CodeUnauthenticated, "a bearer token or browser session is required")
				}
				claims, err = verifyToken(key, fields[1], now)
				if err != nil {
					return nil, rpcError(connect.CodeUnauthenticated, "invalid bearer token")
				}
			}
			procedure := req.Spec().Procedure
			id := identity{claims: claims, actor: claims.Subject, action: strings.TrimPrefix(procedure, "/"+nexusv1connect.ModerationServiceName+"/"), target: auditTarget(req.Any())}
			if browser {
				id.actor = session.GetPlayer().GetUuid()
			}
			delegated := strings.HasPrefix(claims.Subject, delegatedPrefix)
			if msg, ok := req.Any().(interface{ GetActorUuid() string }); ok && msg.GetActorUuid() != "" {
				if !delegated {
					err = rpcError(connect.CodePermissionDenied, "only a trusted staff proxy can supply an actor")
				} else {
					if player, parseErr := parseID(msg.GetActorUuid()); parseErr != nil {
						err = parseErr
					} else {
						id.actor = player
					}
				}
			}
			var response connect.AnyResponse
			if err == nil && !(browser && browserProcedure(procedure) || allowed(claims, procedure)) {
				err = rpcError(connect.CodePermissionDenied, "service role cannot perform this action")
			}
			if err == nil && backend(claims) {
				if s.workloads != nil {
					err = s.workloads.AuthorizeModerationWorkload(ctx, claims, procedure)
				} else if claims.ServerUID != "" {
					err = rpcError(connect.CodePermissionDenied, "no workload moderation policy is configured")
				}
			}
			if err == nil && id.delegatedPlayer() {
				id.rank, err = s.authorizeStaffPlayer(ctx, id.actor, req.Any())
			}
			if err == nil {
				response, err = next(context.WithValue(ctx, identityKey{}, id), req)
			}
			err = s.rpcFailure(ctx, err)
			if (browser || staff(claims)) && (err != nil || readProcedure(procedure)) {
				result := "ok"
				if err != nil {
					result = connect.CodeOf(err).String()
				}
				auditCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
				defer cancel()
				auditErr := s.store.Transact(auditCtx, func(tx Transaction) error {
					return tx.AppendAudit(auditCtx, id.audit(now, result))
				})
				if auditErr != nil {
					failure := s.rpcFailure(ctx, auditErr)
					if err == nil {
						return nil, failure
					}
				}
			}
			return response, err
		}
	}
}

func (id identity) audit(now time.Time, result string) Audit {
	return Audit{Principal: id.claims.Subject, Actor: id.actor, Action: id.action, Target: id.target, At: now, Result: result, Detail: id.detail}
}

func auditTarget(msg any) string {
	var raw string
	if r, ok := msg.(interface{ GetPunishmentId() string }); ok {
		raw = r.GetPunishmentId()
	}
	if r, ok := msg.(interface{ GetReportId() string }); ok && raw == "" {
		raw = r.GetReportId()
	}
	if r, ok := msg.(interface{ GetPlayerUuid() string }); ok && raw == "" {
		raw = r.GetPlayerUuid()
	}
	if r, ok := msg.(interface{ GetTargetUuid() string }); ok && raw == "" {
		raw = r.GetTargetUuid()
	}
	if raw == "" {
		return ""
	}
	id, _ := parseID(raw)
	return id
}

func browserProcedure(procedure string) bool {
	switch procedure {
	case nexusv1connect.ModerationServiceIssuePunishmentProcedure,
		nexusv1connect.ModerationServiceExtendPunishmentProcedure,
		nexusv1connect.ModerationServiceRevokePunishmentProcedure,
		nexusv1connect.ModerationServiceHistoryProcedure,
		nexusv1connect.ModerationServiceFindAltsProcedure,
		nexusv1connect.ModerationServiceListReportsProcedure,
		nexusv1connect.ModerationServiceClaimReportProcedure,
		nexusv1connect.ModerationServiceAddReportNoteProcedure,
		nexusv1connect.ModerationServiceResolveReportProcedure:
		return true
	default:
		return false
	}
}

func allowed(claims platform.Claims, procedure string) bool {
	if claims.ServerUID != "" && !backend(claims) {
		return false
	}
	switch procedure {
	case nexusv1connect.ModerationServiceGetActivePunishmentsProcedure:
		return staff(claims) || backend(claims) || claims.Role == "proxy"
	case nexusv1connect.ModerationServiceCreateReportProcedure:
		return staff(claims) || backend(claims)
	default:
		return staff(claims)
	}
}

func readProcedure(procedure string) bool {
	switch procedure {
	case nexusv1connect.ModerationServiceGetActivePunishmentsProcedure, nexusv1connect.ModerationServiceFindAltsProcedure,
		nexusv1connect.ModerationServiceHistoryProcedure, nexusv1connect.ModerationServiceListReportsProcedure:
		return true
	default:
		return false
	}
}

func rpcError(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}
func invalid(message string) error { return rpcError(connect.CodeInvalidArgument, message) }

func (s *service) rpcFailure(ctx context.Context, err error) error {
	var rpc *connect.Error
	switch {
	case err == nil, errors.As(err, &rpc):
		return err
	case errors.Is(err, ErrNotFound):
		return rpcError(connect.CodeNotFound, "no matching moderation record")
	case errors.Is(err, ErrReportLimited):
		return rpcError(connect.CodeResourceExhausted, "too many recent reports from this player")
	case errors.Is(err, ErrReportDuplicate):
		return rpcError(connect.CodeAlreadyExists, "this player was already reported for this recently")
	case errors.Is(err, ErrConflict):
		return rpcError(connect.CodeFailedPrecondition, "report cannot be changed from its current state or by this actor")
	case errors.Is(err, context.Canceled):
		return rpcError(connect.CodeCanceled, "request canceled")
	case errors.Is(err, context.DeadlineExceeded):
		return rpcError(connect.CodeDeadlineExceeded, "request deadline exceeded")
	default:
		// Database error details can contain report text or an IP digest.
		var sqlState interface{ SQLState() string }
		if errors.As(err, &sqlState) {
			s.log.ErrorContext(ctx, "moderation database operation failed", "sqlstate", sqlState.SQLState())
		} else {
			s.log.ErrorContext(ctx, "moderation operation failed", "error_type", fmt.Sprintf("%T", err))
		}
		return rpcError(connect.CodeInternal, "moderation operation failed")
	}
}

func parseID(raw string) (string, error) {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return "", invalid("a valid UUID is required")
	}
	return id.String(), nil
}

func validateText(value string, maxBytes int, required bool) bool {
	return len(value) <= maxBytes && !strings.ContainsRune(value, 0) && (!required || strings.TrimSpace(value) != "")
}

func pageOptions(token string, size int32) (Page, error) {
	if size < 0 || size > 100 {
		return Page{}, invalid("page size must be between 1 and 100")
	}
	if size == 0 {
		size = 20
	}
	var err error
	if token != "" {
		token, err = parseID(token)
		if err != nil {
			return Page{}, invalid("invalid page token")
		}
	}
	return Page{Before: token, Limit: int(size) + 1}, nil
}

func nextPage[T interface{ GetId() string }](values []T, page Page) ([]T, string) {
	if len(values) < page.Limit {
		return values, ""
	}
	return values[:page.Limit-1], values[page.Limit-2].GetId()
}

func enqueue(ctx context.Context, tx Transaction, subject string, message proto.Message) error {
	data, err := proto.Marshal(message)
	if err != nil {
		return err
	}
	return tx.Enqueue(ctx, Event{Subject: subject, Data: data})
}

func notice(p *v1.Punishment) *v1.Punishment {
	return &v1.Punishment{
		Id: p.Id, PlayerUuid: p.PlayerUuid, Kind: p.Kind, ServerId: p.ServerId, Reason: p.Reason,
		IssuedAt: p.IssuedAt, ExpiresAt: p.ExpiresAt, RevokedAt: p.RevokedAt, MatchesIp: p.MatchesIp,
	}
}

func emitPunishment(ctx context.Context, tx Transaction, p *v1.Punishment) error {
	id, err := uuid.NewV7()
	if err != nil {
		return err
	}
	return enqueue(ctx, tx, SubjectPunishment, &v1.PunishmentEvent{EventId: id.String(), Punishment: notice(p)})
}

func (s *service) mutate(ctx context.Context, now time.Time, apply func(Transaction) error) error {
	id := caller(ctx)
	return s.store.Transact(ctx, func(tx Transaction) error {
		if err := apply(tx); err != nil {
			return err
		}
		return tx.AppendAudit(ctx, id.audit(now, "ok"))
	})
}
