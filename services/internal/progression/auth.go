package progression

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"google.golang.org/protobuf/proto"
)

type callerKey struct{}

type caller struct {
	role, player, subject string
	bound                 bool
	staffRank             roles.Rank
	readRoles             func(context.Context, string) ([]string, error)
}

// WorkloadGuard verifies bound service tokens and the proxy's fresh player location.
type WorkloadGuard interface {
	CurrentWorkload(context.Context, platform.Claims) bool
	GameReadWorkload(context.Context, platform.Claims) (game, group string, allowed bool)
	PlayerOnWorkload(platform.Claims, string) bool
}

// Handler mounts the Connect API. Install webauth middleware outside this
// handler to enable browser session identity.
func (s *Service) Handler(key ed25519.PublicKey, guard WorkloadGuard, gameServerReads bool, log *slog.Logger) (string, http.Handler) {
	if log == nil {
		log = slog.Default()
	}
	return nexusv1connect.NewProgressionServiceHandler(s, connect.WithReadMaxBytes(1<<20),
		connect.WithInterceptors(s.authenticate(key, guard, gameServerReads, log)))
}

func (s *Service) authenticate(key ed25519.PublicKey, guard WorkloadGuard, gameServerReads bool, log *slog.Logger) connect.UnaryInterceptorFunc {
	return func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
			defer cancel()
			who, err := s.caller(ctx, req, key, guard, gameServerReads)
			if err != nil {
				return nil, err
			}
			if err := s.limitRead(ctx, req, who); err != nil {
				return nil, err
			}
			response, err := next(context.WithValue(ctx, callerKey{}, who), req)
			var rpc *connect.Error
			if err != nil && !errors.As(err, &rpc) {
				log.ErrorContext(ctx, "progression RPC failed", "procedure", req.Spec().Procedure, "error", err)
				switch {
				case errors.Is(err, context.DeadlineExceeded):
					return nil, rpcError(connect.CodeDeadlineExceeded, "progression request timed out")
				case errors.Is(err, context.Canceled):
					return nil, rpcError(connect.CodeCanceled, "progression request canceled")
				default:
					return nil, rpcError(connect.CodeInternal, "progression request failed")
				}
			}
			if err == nil {
				response.Header().Set("Cache-Control", "no-store")
			}
			return response, err
		}
	}
}

func (s *Service) limitRead(ctx context.Context, req connect.AnyRequest, who caller) error {
	var limiter *webauth.PublicReadLimiter
	switch req.Spec().Procedure {
	case nexusv1connect.ProgressionServiceGetBattlePassProcedure:
		if who.role == "web" {
			return s.passSessionReads.AllowClient(who.player, s.now())
		}
		limiter = &s.passPreviewReads
	case nexusv1connect.ProgressionServiceGetProgressionProfileProcedure:
		limiter = &s.profileReads
	case nexusv1connect.ProgressionServiceGetProgressionLeaderboardProcedure:
		limiter = &s.leaderboardReads
	}
	if limiter == nil || who.role != "" {
		return nil
	}
	return limiter.Allow(ctx, req.Peer().Addr, s.now())
}

func (s *Service) caller(ctx context.Context, req connect.AnyRequest, key ed25519.PublicKey, guard WorkloadGuard, gameServerReads bool) (caller, error) {
	auth := req.Header().Get("Authorization")
	if auth == "" {
		if player := webauth.Session(ctx).GetPlayer().GetUuid(); player != "" {
			who := caller{role: "web", player: player}
			switch req.Spec().Procedure {
			case nexusv1connect.ProgressionServiceListRankedReviewsProcedure, nexusv1connect.ProgressionServiceReviewRankedResultProcedure:
				reader, ok := guard.(interface {
					PlayerRoleIDs(context.Context, string) ([]string, error)
				})
				if !ok {
					return caller{}, rpcError(connect.CodeUnavailable, "player roles are unavailable")
				}
				who.readRoles = reader.PlayerRoleIDs
				held, err := who.readRoles(ctx, player)
				if err != nil {
					return caller{}, rpcError(connect.CodeUnavailable, "player roles are unavailable")
				}
				who.staffRank = roles.RankOf(held)
			}
			return who, nil
		}
		return caller{}, nil
	}
	token := strings.Fields(auth)
	if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
		return caller{}, rpcError(connect.CodeUnauthenticated, "invalid bearer token")
	}
	claims, err := platform.VerifyToken(key, token[1], s.now())
	if err != nil || (claims.ServerUID != "" && (guard == nil || !guard.CurrentWorkload(ctx, claims))) {
		return caller{}, rpcError(connect.CodeUnauthenticated, "invalid progression service credential")
	}
	who := caller{role: claims.Role, subject: claims.Subject, bound: claims.ServerUID != ""}
	if msg, ok := req.Any().(*v1.RecordParkourTimeRequest); ok && claims.Role == "lobby" && claims.ServerUID != "" {
		id, err := playerID(msg.GetPlayer().GetUuid())
		if err != nil {
			return caller{}, err
		}
		if guard.PlayerOnWorkload(claims, id) {
			who.player = id
		}
	}
	if msg, ok := req.Any().(interface{ GetActorUuid() string }); ok && claims.Role == "lobby" && who.bound && msg.GetActorUuid() != "" {
		id, err := playerID(msg.GetActorUuid())
		if err != nil {
			return caller{}, err
		}
		if !guard.PlayerOnWorkload(claims, id) {
			return caller{}, rpcError(connect.CodePermissionDenied, "player is not on this lobby")
		}
		who.player = id
	}
	if msg, ok := req.Any().(*v1.GetProgressionProfileRequest); ok && gameServerReads && claims.Role == "server" &&
		claims.ServerUID != "" && msg.ActorUuid != "" {
		target, err := playerID(msg.PlayerUuid)
		if err != nil {
			return caller{}, err
		}
		supplied, err := playerID(msg.ActorUuid)
		_, _, allowed := guard.GameReadWorkload(ctx, claims)
		if allowed && err == nil && supplied == target && guard.PlayerOnWorkload(claims, target) {
			who.player = target
		}
	}
	if msg, ok := req.Any().(*v1.GetProgressionLeaderboardRequest); ok && gameServerReads && claims.Role == "server" &&
		who.bound && msg.ActorUuid != "" {
		id, err := playerID(msg.ActorUuid)
		if err != nil {
			return caller{}, err
		}
		game, _, allowed := guard.GameReadWorkload(ctx, claims)
		if allowed && game == msg.GameType && guard.PlayerOnWorkload(claims, id) {
			who.player = id
		}
	}
	return who, nil
}

func actor(ctx context.Context, raw string) (string, error) {
	id, err := optionalActor(ctx, raw)
	if err != nil || id != "" {
		return id, err
	}
	return "", rpcError(connect.CodeUnauthenticated, "player authentication is required")
}

func optionalActor(ctx context.Context, raw string) (string, error) {
	who, _ := ctx.Value(callerKey{}).(caller)
	switch who.role {
	case "server":
		return who.player, nil
	case "web":
		if raw != "" {
			chosen, err := playerID(raw)
			if err != nil || chosen != who.player {
				return "", rpcError(connect.CodePermissionDenied, "actor does not match the session")
			}
		}
		return playerID(who.player)
	case "lobby", "proxy":
		if raw == "" {
			return "", nil
		}
		id, err := playerID(raw)
		if err == nil && who.role == "lobby" && who.bound && id != who.player {
			return "", rpcError(connect.CodePermissionDenied, "player is not on this lobby")
		}
		return id, err
	default:
		// Public reads ignore any actor supplied without a trusted identity.
	}
	return "", nil
}

func administrator(ctx context.Context) (string, error) {
	who, _ := ctx.Value(callerKey{}).(caller)
	if who.role != "admin" {
		return "", rpcError(connect.CodePermissionDenied, "an admin credential is required")
	}
	return who.subject, nil
}

func respond[T any, P interface {
	*T
	proto.Message
}](value P, err error) (*connect.Response[T], error) {
	if err != nil {
		return nil, err
	}
	return connect.NewResponse((*T)(value)), nil
}
