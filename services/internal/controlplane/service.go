// Package controlplane implements the Nexus networking APIs and background workers.
package controlplane

import (
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"github.com/prometheus/client_golang/prometheus"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// Config configures the namespace, routing and time limits used by the service.
type Config struct {
	Namespace            string
	PaperModeration      bool
	GameServerReads      bool
	PlayDomain           string
	PingCooldown         time.Duration
	DefaultBootTime      time.Duration
	TicketTimeout        time.Duration
	ReservationTTL       time.Duration
	PriorityMaxWait      time.Duration
	DispatchBatchSize    int
	DispatchMaxBatchSize int
}

// DefaultConfig returns the baseline control-plane settings.
func DefaultConfig() Config {
	return Config{
		Namespace: "nexus", PlayDomain: "play.example.test",
		PingCooldown: time.Minute, DefaultBootTime: 30 * time.Second,
		TicketTimeout: 5 * time.Minute, ReservationTTL: 15 * time.Second, PriorityMaxWait: time.Minute,
		DispatchBatchSize: 64, DispatchMaxBatchSize: 512,
	}
}

// EventBus publishes Nexus messages and provides live server heartbeats.
type EventBus interface {
	Publish(context.Context, string, []byte) error
	Servers() []LiveServer
	PlayerServer(playerID string) string
	Ready() bool
}

// Service implements the generated Connect handlers.
type Service struct {
	config         Config
	store          Store
	kube           client.Client
	catalog        client.Reader
	bus            EventBus
	log            *slog.Logger
	now            func() time.Time
	resolve        dnsResolver
	hostCache      *hostCache
	credentials    *serverCredentials
	browserAuth    bool
	regionPlans    map[string]string
	snapshotTarget SnapshotTarget
	purgeSnapshots SnapshotPurgeFunc
	operationLocks [64]chan struct{}
	seasonalModes  func(context.Context, time.Time) (map[string]bool, error)
	ranked         *rankedMatchmaking
	dispatchMu     sync.Mutex
	dispatchAfter  string
	supporters     *supporterAccess
	hosting        *hostingService
	// unboundWorkloadTokens is set only by the Kubernetes-free development mode.
	unboundWorkloadTokens bool
	socialPartyCommand    socialPartyCommand

	tournamentArenaLimit int
	admitArenaResult     func(context.Context, *v1.MatchResultEvent) error

	officialServers map[string]officialServer
}

// NewService constructs a service with the given external dependencies.
func NewService(config Config, store Store, kube client.Client, bus EventBus, log *slog.Logger) (*Service, error) {
	var valid bool
	if config.PlayDomain, valid = normalizeHost(config.PlayDomain); !valid || len(config.PlayDomain) > 189 {
		return nil, errors.New("play domain is not a valid DNS name")
	}
	if config.Namespace == "" || config.PingCooldown <= 0 || config.DefaultBootTime < time.Second ||
		config.DefaultBootTime > 30*time.Minute || config.TicketTimeout < time.Second || config.ReservationTTL <= 0 {
		return nil, errors.New("namespace and positive control-plane durations are required (boot time 1s to 30m)")
	}
	if config.PriorityMaxWait < 0 {
		return nil, errors.New("queue priority maximum wait must be non-negative")
	}
	if config.DispatchBatchSize < 1 || config.DispatchMaxBatchSize < config.DispatchBatchSize ||
		config.DispatchMaxBatchSize > maxQueuedTickets {
		return nil, fmt.Errorf("matchmaking dispatch batch sizes must satisfy 1 <= base <= max <= %d", maxQueuedTickets)
	}
	if log == nil {
		log = slog.Default()
	}
	s := &Service{
		config: config, store: store, kube: kube, catalog: kube, bus: bus, log: log, now: time.Now,
		resolve: systemResolver(), hostCache: newHostCache(),
	}
	for i := range s.operationLocks {
		s.operationLocks[i] = make(chan struct{}, 1)
	}
	return s, nil
}

var rpcCalls = prometheus.NewCounterVec(prometheus.CounterOpts{
	Name: "nexus_controlplane_rpc_requests_total",
	Help: "Completed Nexus RPCs by procedure and outcome.",
}, []string{"procedure", "code"})

var rpcDuration = prometheus.NewHistogramVec(prometheus.HistogramOpts{
	Name: "nexus_controlplane_rpc_duration_seconds",
	Help: "Duration of Nexus RPC handling.",
}, []string{"procedure"})

func init() { prometheus.MustRegister(rpcCalls, rpcDuration) }

// EnableBrowserAuth allows the dashboard's public reads and verified same-origin sessions.
// The outer HTTP handler must install the webauth middleware before serving traffic.
func (s *Service) EnableBrowserAuth() { s.browserAuth = true }

// GuardModerationRPC restricts what an issued workload credential may ask of
// the moderation service. A token bound to a MinecraftServer must belong to
// the live object it names, and may then only read a player's active
// punishments and file reports. Other credentials pass through to the
// moderation service's own role checks.
func (s *Service) GuardModerationRPC(publicKey ed25519.PublicKey, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		token := strings.Fields(r.Header.Get("Authorization"))
		if len(token) == 2 && strings.EqualFold(token[0], "Bearer") {
			claims, err := platform.VerifyToken(publicKey, token[1], s.now())
			if err == nil && claims.ServerUID != "" {
				cr, current := s.currentWorkloadServer(r.Context(), claims)
				if !current {
					http.Error(w, "service credential has no active MinecraftServer", http.StatusUnauthorized)
					return
				}
				if isGameReadWorkload(cr) && !s.config.PaperModeration {
					http.Error(w, "game workload credentials have no moderation scope", http.StatusForbidden)
					return
				}
				switch r.URL.Path {
				case nexusv1connect.ModerationServiceGetActivePunishmentsProcedure,
					nexusv1connect.ModerationServiceCreateReportProcedure:
				default:
					http.Error(w, "service role cannot perform this action", http.StatusForbidden)
					return
				}
			}
		}
		next.ServeHTTP(w, r)
	})
}

// Handler mounts the authenticated Connect services and HTTP health probes.
func (s *Service) Handler(publicKey ed25519.PublicKey, synced func() bool) http.Handler {
	mux := http.NewServeMux()
	options := connect.WithOptions(connect.WithInterceptors(s.interceptor(publicKey)), connect.WithReadMaxBytes(1<<20))
	mux.Handle(matchresult.Procedure, s.matchHandler(publicKey))
	mux.Handle(sessionresult.Procedure, s.sessionHandler(publicKey))
	mux.Handle(nexusv1connect.NewServerServiceHandler(s, options))
	s.mountHosting(mux, options)
	mux.Handle(nexusv1connect.NewTemplateServiceHandler(s, options))
	mux.Handle(nexusv1connect.NewPlayerServiceHandler(s, options))
	mux.Handle(nexusv1connect.NewMatchmakingServiceHandler(s, options))
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("ok\n"))
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), time.Second)
		defer cancel()
		if (synced != nil && !synced()) || !s.bus.Ready() || s.store.Ping(ctx) != nil {
			http.Error(w, "not ready", http.StatusServiceUnavailable)
			return
		}
		_, _ = w.Write([]byte("ready\n"))
	})
	return mux
}

type identityKey struct{}

func identity(ctx context.Context) platform.Claims {
	claims, _ := ctx.Value(identityKey{}).(platform.Claims)
	return claims
}

func (s *Service) interceptor(publicKey ed25519.PublicKey) connect.UnaryInterceptorFunc {
	return func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (response connect.AnyResponse, err error) {
			started := time.Now()
			procedure := req.Spec().Procedure
			defer func() {
				if panicValue := recover(); panicValue != nil {
					s.log.ErrorContext(ctx, "RPC panic", "procedure", procedure, "panic", panicValue)
					response, err = nil, rpcError(connect.CodeInternal, "internal error")
				}
				var rpcErr *connect.Error
				if err != nil && !errors.As(err, &rpcErr) {
					s.log.ErrorContext(ctx, "RPC failed", "procedure", procedure, "error", err)
					switch {
					case errors.Is(err, context.DeadlineExceeded):
						err = rpcError(connect.CodeDeadlineExceeded, "request deadline exceeded")
					case errors.Is(err, context.Canceled):
						err = rpcError(connect.CodeCanceled, "request canceled")
					default:
						err = rpcError(connect.CodeInternal, "internal error")
					}
				}
				code := "ok"
				if err != nil {
					code = connect.CodeOf(err).String()
				}
				elapsed := time.Since(started)
				rpcCalls.WithLabelValues(procedure, code).Inc()
				rpcDuration.WithLabelValues(procedure).Observe(elapsed.Seconds())
				s.log.InfoContext(ctx, "RPC", "procedure", procedure, "code", code, "elapsed", elapsed)
			}()

			request, cancel := context.WithTimeout(ctx, 15*time.Second)
			defer cancel()
			if s.browserAuth {
				claims, handled, err := webauth.BrowserClaims(request, req)
				if handled {
					if err != nil {
						return nil, err
					}
					response, err := next(context.WithValue(request, identityKey{}, claims), req)
					if err == nil {
						webauth.FilterBrowserResponse(req, response)
					}
					return response, err
				}
			}
			token := strings.Fields(req.Header().Get("Authorization"))
			if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
				return nil, rpcError(connect.CodeUnauthenticated, "a bearer token is required")
			}
			claims, err := platform.VerifyToken(publicKey, token[1], s.now())
			if err != nil {
				return nil, rpcError(connect.CodeUnauthenticated, "invalid bearer token")
			}
			if !procedureAllowed(claims, procedure, req.Any()) {
				return nil, rpcError(connect.CodePermissionDenied, "service role cannot perform this action")
			}
			if claims.ServerUID != "" {
				cr, current := s.currentWorkloadServer(request, claims)
				if !current {
					return nil, rpcError(connect.CodeUnauthenticated, "service credential has no active MinecraftServer")
				}
				if err := s.checkGameWorkload(cr, claims, procedure, req.Any()); err != nil {
					return nil, err
				}
			}
			return next(context.WithValue(request, identityKey{}, claims), req)
		}
	}
}

func (s *Service) checkGameWorkload(cr *api.MinecraftServer, claims platform.Claims, procedure string, message any) error {
	if !s.config.GameServerReads || !isGameReadWorkload(cr) {
		return nil
	}
	if procedure == nexusv1connect.PlayerServiceGetPlayerRolesProcedure {
		for _, raw := range message.(*v1.GetPlayerRolesRequest).GetUuids() {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			if !s.PlayerOnWorkload(claims, id) {
				return rpcError(connect.CodePermissionDenied, "player is not on this game server")
			}
		}
		return nil
	}
	return rpcError(connect.CodePermissionDenied, "game workload credentials are limited to player reads")
}

func procedureAllowed(claims platform.Claims, procedure string, message any) bool {
	if allowed, hosting := hostingProcedureAllowed(claims, procedure, message); hosting {
		return allowed
	}
	if claims.Role == "admin" {
		return true
	}
	if procedure == nexusv1connect.PlayerServiceGetPlayerRolesProcedure {
		// Roles are public display data. Every workload that applies role
		// permission bundles may read them, including world-scoped credentials.
		return claims.Role == "proxy" || claims.Role == "lobby" || claims.Role == "server"
	}
	if scopedPersistent(claims) {
		switch procedure {
		case nexusv1connect.ServerServiceGetServerProcedure, nexusv1connect.ServerServiceUpdateServerProcedure,
			nexusv1connect.ServerServiceStopServerProcedure:
			request, ok := message.(interface{ GetId() string })
			return ok && claims.Subject == "server:"+request.GetId()
		default:
			return false
		}
	}
	switch procedure {
	case nexusv1connect.ServerServiceResolveHostProcedure, nexusv1connect.PlayerServiceTouchProfileProcedure:
		return claims.Role == "proxy"
	case nexusv1connect.ServerServiceGetServerProcedure:
		request, _ := message.(*v1.GetServerRequest)
		return claims.Role == "proxy" || claims.Role == "lobby" ||
			request != nil && (claims.Role == "server" || claims.Role == "agent") &&
				strings.HasSuffix(claims.Subject, ":"+request.Id)
	case nexusv1connect.PlayerServiceGetProfileProcedure, nexusv1connect.PlayerServiceGetStatsProcedure,
		nexusv1connect.PlayerServiceLeaderboardProcedure, nexusv1connect.MatchmakingServiceGetQueuesProcedure:
		return claims.Role == "lobby" || claims.Role == "proxy" || claims.Role == "server"
	case nexusv1connect.ServerServiceCreateServerProcedure, nexusv1connect.ServerServiceListServersProcedure,
		nexusv1connect.ServerServiceUpdateServerProcedure, nexusv1connect.ServerServiceStartServerProcedure,
		nexusv1connect.ServerServiceStopServerProcedure, nexusv1connect.ServerServiceDeleteServerProcedure,
		nexusv1connect.ServerServiceAddCustomDomainProcedure, nexusv1connect.TemplateServiceListTemplatesProcedure,
		nexusv1connect.MatchmakingServiceEnqueueProcedure, nexusv1connect.MatchmakingServiceDequeueProcedure,
		nexusv1connect.MatchmakingServiceGetTicketProcedure, nexusv1connect.PlayerServiceGetPartyProcedure,
		nexusv1connect.PlayerServiceInviteToPartyProcedure, nexusv1connect.PlayerServiceAcceptPartyInviteProcedure,
		nexusv1connect.PlayerServiceLeavePartyProcedure:
		return claims.Role == "lobby" || claims.Role == "proxy"
	default:
		return false
	}
}

func scopedPersistent(claims platform.Claims) bool {
	return claims.Role == "server" && claims.ServerUID != ""
}

func rpcError(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}

func invalid(message string) error { return rpcError(connect.CodeInvalidArgument, message) }

func playerID(raw string) (string, error) {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return "", invalid("a valid player UUID is required")
	}
	return id.String(), nil
}

func optionalPlayerID(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	return playerID(raw)
}

func actor(ctx context.Context, raw string) (string, error) {
	if identity(ctx).Role == "admin" {
		return optionalPlayerID(raw)
	}
	return playerID(raw)
}

// trustedRosterActor reports whether the caller can vouch for the acting
// player: a lobby or proxy that authenticated the connection, the player's own
// web session, or an administrator. A world's own token cannot, because the
// world could otherwise assert its owner's UUID to rewrite its roster.
func trustedRosterActor(ctx context.Context) bool {
	switch identity(ctx).Role {
	case "admin", "proxy", "lobby", "player":
		return true
	default:
		return false
	}
}
