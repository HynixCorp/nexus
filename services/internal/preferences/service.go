package preferences

import (
	"context"
	"crypto/ed25519"
	"errors"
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
)

const (
	groupNamespace  = "buildbattle.recent-themes"
	localeNamespace = "ui.locale"
)

var namespacePattern = regexp.MustCompile(`^[a-z][a-z0-9_-]*(\.[a-z0-9][a-z0-9_-]*)+$`)

// Workloads verifies issued credentials against live servers and fresh proxy locations.
type Workloads interface {
	// GameReadWorkload returns the workload's game and durable group, or allows a bound lobby.
	GameReadWorkload(context.Context, platform.Claims) (game, group string, allowed bool)
	PlayerOnWorkload(platform.Claims, string) bool
}

// ExtraLayouts reads the number of additional layout slots from active economy entitlements.
type ExtraLayouts func(context.Context, string) (int32, error)

type service struct {
	store Store
	extra ExtraLayouts
}

type access struct {
	scope
	slots int32
}

type accessKey struct{}

type scopedRequest interface{ GetScope() *v1.PreferenceScope }

// Handler mounts preference RPCs. Wrap it in webauth middleware for browser sessions.
func Handler(store Store, key ed25519.PublicKey, workloads Workloads, extra ExtraLayouts, log *slog.Logger) (string, http.Handler) {
	s := &service{store: store, extra: extra}
	if log == nil {
		log = slog.Default()
	}
	auth := connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
			defer cancel()
			target, err := s.authorize(ctx, req, key, workloads)
			if err == nil {
				var reply connect.AnyResponse
				reply, err = next(context.WithValue(ctx, accessKey{}, target), req)
				if err == nil {
					reply.Header().Set("Cache-Control", "no-store")
					return reply, nil
				}
			}
			var known *connect.Error
			switch {
			case errors.As(err, &known):
				return nil, err
			case errors.Is(err, errConflict):
				return nil, connect.NewError(connect.CodeAborted, err)
			case errors.Is(err, errLimit):
				return nil, connect.NewError(connect.CodeResourceExhausted, err)
			case errors.Is(err, context.DeadlineExceeded):
				return nil, connect.NewError(connect.CodeDeadlineExceeded, err)
			case errors.Is(err, context.Canceled):
				return nil, connect.NewError(connect.CodeCanceled, err)
			default:
				log.ErrorContext(ctx, "preference request failed", "procedure", req.Spec().Procedure, "error", err)
				return nil, failure(connect.CodeInternal, "preference request failed")
			}
		}
	})
	return nexusv1connect.NewPreferencesServiceHandler(s, connect.WithReadMaxBytes(32<<10), connect.WithInterceptors(auth))
}

func failure(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}

func canonicalPlayer(raw string) string {
	parsed, err := uuid.Parse(raw)
	if err != nil || len(raw) != 36 || parsed == uuid.Nil {
		return ""
	}
	return parsed.String()
}

func (s *service) authorize(ctx context.Context, req connect.AnyRequest, key ed25519.PublicKey, workloads Workloads) (access, error) {
	scoped, ok := req.Any().(scopedRequest)
	if !ok {
		if req.Header().Get("Authorization") != "" {
			return access{}, failure(connect.CodePermissionDenied, "namespace management requires a browser session")
		}
		player := webauth.Session(ctx).GetPlayer().GetUuid()
		if player == "" {
			return access{}, failure(connect.CodeUnauthenticated, "sign in to access preferences")
		}
		return access{scope: scope{owner: "player:" + player}}, nil
	}
	input := scoped.GetScope()
	namespace, rawPlayer := input.GetNamespace(), input.GetPlayerUuid()
	target := access{scope: scope{namespace: namespace}, slots: 1}
	if len(namespace) > 80 || !namespacePattern.MatchString(namespace) {
		return access{}, failure(connect.CodeInvalidArgument, "invalid preference namespace")
	}
	player := canonicalPlayer(rawPlayer)
	denied := failure(connect.CodePermissionDenied, "caller cannot access this preference scope")
	auth := req.Header().Get("Authorization")
	if auth == "" {
		session := webauth.Session(ctx).GetPlayer().GetUuid()
		if session == "" {
			return access{}, failure(connect.CodeUnauthenticated, "sign in to access preferences")
		}
		if input.GetServerGroup() || namespace == groupNamespace || rawPlayer != "" && player != session {
			return access{}, denied
		}
		player = session
	} else {
		fields := strings.Fields(auth)
		if len(fields) != 2 || !strings.EqualFold(fields[0], "bearer") {
			return access{}, failure(connect.CodeUnauthenticated, "invalid bearer token")
		}
		claims, err := platform.VerifyToken(key, fields[1], time.Now())
		if err != nil {
			return access{}, failure(connect.CodeUnauthenticated, "invalid bearer token")
		}
		if workloads == nil || claims.ServerUID == "" || claims.Role != "server" && claims.Role != "lobby" {
			return access{}, denied
		}
		game, group, allowed := workloads.GameReadWorkload(ctx, claims)
		if !allowed {
			return access{}, denied
		}
		if input.GetServerGroup() {
			if rawPlayer != "" || namespace != groupNamespace || game != "buildbattle" || group == "" {
				return access{}, denied
			}
			target.owner = "group:" + group
			return target, nil
		}
		if player == "" {
			return access{}, failure(connect.CodeInvalidArgument, "a valid player UUID is required")
		}
		if namespace == groupNamespace ||
			(claims.Role != "lobby" && namespace != visibilityNamespace && namespace != localeNamespace &&
				!gameNamespace(game, namespace)) ||
			!workloads.PlayerOnWorkload(claims, player) {
			return access{}, denied
		}
	}

	target.owner = "player:" + player
	if s.extra != nil && layoutNamespace(namespace) && req.Spec().Procedure != nexusv1connect.PreferencesServiceDeletePreferenceProcedure {
		extra, err := s.extra(ctx, player)
		if err != nil {
			return access{}, err
		}
		target.slots += min(max(extra, 0), maxSlots-1)
	}
	return target, nil
}

func layoutNamespace(namespace string) bool {
	return namespace == "bridge.hotbar" || strings.HasPrefix(namespace, "duels.kit.")
}

func gameNamespace(game, namespace string) bool {
	return game != "" && strings.HasPrefix(namespace, game+".")
}

func (s *service) ListPreferences(ctx context.Context, _ *connect.Request[v1.ListPreferencesRequest]) (*connect.Response[v1.ListPreferencesResponse], error) {
	target := ctx.Value(accessKey{}).(access)
	documents, err := s.store.list(ctx, target.scope)
	if err != nil {
		return nil, err
	}
	reply := &v1.ListPreferencesResponse{WritableSlots: target.slots}
	for _, d := range documents {
		reply.Documents = append(reply.Documents, d.proto())
	}
	return connect.NewResponse(reply), nil
}

func (s *service) PutPreference(ctx context.Context, req *connect.Request[v1.PutPreferenceRequest]) (*connect.Response[v1.PutPreferenceResponse], error) {
	target := ctx.Value(accessKey{}).(access)
	m := req.Msg
	if m.Slot < 0 || m.Slot >= maxSlots || m.ExpectedVersion < 0 || len(m.Data) > maxDocumentBytes {
		return nil, failure(connect.CodeInvalidArgument, "invalid preference slot, version or document size")
	}
	if m.Slot >= target.slots {
		return nil, failure(connect.CodeResourceExhausted, "slot exceeds the current preference entitlement")
	}
	d, err := s.store.put(ctx, target.scope, document{slot: m.Slot, data: m.Data, version: m.ExpectedVersion})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.PutPreferenceResponse{Document: d.proto()}), nil
}

func (s *service) DeletePreference(ctx context.Context, req *connect.Request[v1.DeletePreferenceRequest]) (*connect.Response[v1.DeletePreferenceResponse], error) {
	m := req.Msg
	if m.Slot < 0 || m.Slot >= maxSlots || m.ExpectedVersion <= 0 {
		return nil, failure(connect.CodeInvalidArgument, "deletion requires a valid slot and version")
	}
	if err := s.store.remove(ctx, ctx.Value(accessKey{}).(access).scope, m.Slot, m.ExpectedVersion); err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.DeletePreferenceResponse{}), nil
}

func (s *service) ListPreferenceNamespaces(ctx context.Context, _ *connect.Request[v1.ListPreferenceNamespacesRequest]) (*connect.Response[v1.ListPreferenceNamespacesResponse], error) {
	rows, err := s.store.namespaces(ctx, ctx.Value(accessKey{}).(access).owner)
	if err != nil {
		return nil, err
	}
	reply := &v1.ListPreferenceNamespacesResponse{}
	for _, ns := range rows {
		reply.Namespaces = append(reply.Namespaces, &v1.PreferenceNamespace{Namespace: ns.name, Version: ns.version})
	}
	return connect.NewResponse(reply), nil
}

func (s *service) ClearPreferenceNamespace(ctx context.Context, req *connect.Request[v1.ClearPreferenceNamespaceRequest]) (*connect.Response[v1.ClearPreferenceNamespaceResponse], error) {
	ns := req.Msg.Namespace
	if len(ns) > 80 || !namespacePattern.MatchString(ns) || ns == groupNamespace || req.Msg.ExpectedVersion <= 0 {
		return nil, failure(connect.CodeInvalidArgument, "clearing requires a valid player namespace and version")
	}
	target := ctx.Value(accessKey{}).(access).scope
	target.namespace = ns
	if err := s.store.clear(ctx, target, req.Msg.ExpectedVersion); err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.ClearPreferenceNamespaceResponse{}), nil
}
