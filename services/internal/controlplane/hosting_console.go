package controlplane

import (
	"context"
	"regexp"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	hostingConsoleSubject = "nexus.hosting.console."
	hostingReplySubject   = "nexus.hosting.reply."
)

type consoleAuditRecord struct {
	Actor, Command, Result string
	At                     time.Time
}

var hostingCommandPatterns = map[string]*regexp.Regexp{
	"list":       regexp.MustCompile(`^list$`),
	"say":        regexp.MustCompile(`^say [ -~]{1,120}$`),
	"time":       regexp.MustCompile(`^time (query (daytime|gametime|day)|set (day|night|noon|midnight|[0-9]{1,5}))$`),
	"weather":    regexp.MustCompile(`^weather (clear|rain|thunder)$`),
	"difficulty": regexp.MustCompile(`^difficulty( (peaceful|easy|normal|hard))?$`),
}

func (s *Service) consoleRequest(ctx context.Context, a hostingAccess, req *v1.HostingConsoleRequest) (*v1.HostingConsoleReply, error) {
	if !a.limits.Console {
		return nil, rpcError(connect.CodePermissionDenied, "the owner's plan does not include console access")
	}
	if a.state.Job.pending() || a.server.Server.Phase != v1.ServerPhase_SERVER_PHASE_READY {
		return nil, rpcError(connect.CodeFailedPrecondition, "console is available while the world is ready")
	}
	pod, err := s.hostingPod(ctx, a.server.Server.Id, a.server.KubeUID)
	if err != nil {
		return nil, err
	}
	req.PodUid = string(pod.UID)
	data, err := proto.Marshal(req)
	if err != nil {
		return nil, err
	}
	call, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	replyTo := hostingReplySubject + a.server.Server.Id + "." + uuid.NewString()
	sub, err := s.hosting.broker.SubscribeSync(replyTo)
	if err != nil {
		return nil, rpcError(connect.CodeUnavailable, "the console broker is unavailable")
	}
	defer sub.Unsubscribe()
	if err := s.hosting.broker.PublishRequest(hostingConsoleSubject+a.server.Server.Id, replyTo, data); err != nil {
		return nil, rpcError(connect.CodeUnavailable, "the console broker is unavailable")
	}
	reply, err := sub.NextMsgWithContext(call)
	if err != nil {
		return nil, rpcError(connect.CodeUnavailable, "the world agent did not acknowledge the request")
	}
	out := new(v1.HostingConsoleReply)
	if len(reply.Data) > 128<<10 || proto.Unmarshal(reply.Data, out) != nil {
		return nil, rpcError(connect.CodeUnavailable, "the world console is unavailable")
	}
	if out.Error == "rate limited" {
		return nil, rpcError(connect.CodeResourceExhausted, "world console log rate limit reached")
	}
	if out.Error != "" {
		return nil, rpcError(connect.CodeUnavailable, "the world console is unavailable")
	}
	return out, nil
}

// GetHostingConsole reads a bounded cursor page of redacted, current-runtime logs.
func (s *Service) GetHostingConsole(ctx context.Context, req *connect.Request[v1.GetHostingConsoleRequest]) (*connect.Response[v1.GetHostingConsoleResponse], error) {
	msg := req.Msg
	if len(msg.Cursor) > 100 {
		return nil, invalid("invalid console cursor")
	}
	a, err := s.hostingRead(ctx, msg.Id, msg.ActorUuid, false)
	if err != nil {
		return nil, err
	}
	reply, err := s.consoleRequest(ctx, a, &v1.HostingConsoleRequest{Cursor: msg.Cursor})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GetHostingConsoleResponse{Lines: reply.Lines, Cursor: reply.Cursor}), nil
}

// RunHostingCommand validates and audits an owner or delegated admin command,
// then sends it once to the active world agent.
func (s *Service) RunHostingCommand(ctx context.Context, req *connect.Request[v1.RunHostingCommandRequest]) (*connect.Response[v1.RunHostingCommandResponse], error) {
	msg := req.Msg
	var a hostingAccess
	verb, _, _ := strings.Cut(msg.Command, " ")
	now := s.now()
	audit := consoleAuditRecord{Command: verb, At: now, Result: "reserved"}
	auditID := uuid.NewString()
	err := s.store.Write(ctx, func(tx transaction) error {
		var err error
		a, err = s.hostingAccess(ctx, tx, msg.Id, msg.ActorUuid, false)
		if err != nil {
			return err
		}
		if !a.limits.Console {
			return rpcError(connect.CodePermissionDenied, "the owner's plan does not include console access")
		}
		if a.state.Job.pending() || a.server.Server.Phase != v1.ServerPhase_SERVER_PHASE_READY {
			return rpcError(connect.CodeFailedPrecondition, "console is available while the world is ready")
		}
		pattern := hostingCommandPatterns[verb]
		policy := s.hosting.config.Console
		if pattern == nil || !slices.Contains(policy.Allow, verb) || slices.Contains(policy.Deny, verb) ||
			len(msg.Command) > 128 || !pattern.MatchString(msg.Command) {
			return rpcError(connect.CodePermissionDenied, "command or arguments are outside the world console policy")
		}
		a.state.Commands = slices.DeleteFunc(a.state.Commands, func(at time.Time) bool {
			return !at.After(now.Add(-time.Minute))
		})
		if len(a.state.Commands) >= policy.CommandsPerMinute {
			return rpcError(connect.CodeResourceExhausted, "world console command rate limit reached")
		}
		a.state.Commands = append(a.state.Commands, now)
		audit.Actor = a.player
		if err := put(tx, hostingAudit, auditID, msg.Id, audit); err != nil {
			return err
		}
		return saveHosting(tx, msg.Id, a.state)
	})
	if err != nil {
		return nil, err
	}
	_, deliveryErr := s.consoleRequest(ctx, a, &v1.HostingConsoleRequest{Command: msg.Command})
	audit.Result = "sent"
	if deliveryErr != nil {
		audit.Result = "unconfirmed"
	}
	update, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Second)
	defer cancel()
	if err := s.store.Write(update, func(tx transaction) error {
		return put(tx, hostingAudit, auditID, msg.Id, audit)
	}); err != nil {
		s.log.WarnContext(ctx, "world console audit result update failed", "audit_id", auditID)
	}
	if deliveryErr != nil {
		return nil, deliveryErr
	}
	return connect.NewResponse(&v1.RunHostingCommandResponse{}), nil
}
