package growth

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
)

// Dependencies connects the service to authoritative player and economy data.
type Dependencies struct {
	Granter       economy.Granter
	SupporterRank func(context.Context, string) (string, error)
	ResolveName   func(context.Context, string) (string, error)
	Profile       func(context.Context, string) (*v1.PlayerProfile, error)
	GamesPlayed   func(context.Context, string) (int64, error)
	ReferralRisk  func(ctx context.Context, referrer, referee string, since time.Time) (observed, shared bool, err error)
	RedeemLink    func(ctx context.Context, code, peer string, headers http.Header) (string, error)
	ValidateLobby func(context.Context, platform.Claims) bool
	PlayerOnLobby func(platform.Claims, string) bool
	Publish       func(context.Context, string, []byte) error
	Online        func(string) bool
	GameType      func(string) string
}

type actorKey struct{}

// Service handles player requests and ingests observed network activity.
type Service struct {
	config           Config
	db               Store
	deps             Dependencies
	now              func() time.Time
	log              *slog.Logger
	discord          discordClient
	discordIPLimit   discordLinkLimiter
	discordUserLimit discordLinkLimiter
}

// NewService initializes the service with validated configuration and dependencies.
func NewService(cfg Config, db Store, deps Dependencies, log *slog.Logger) (*Service, error) {
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	if log == nil {
		log = slog.Default()
	}
	return &Service{config: cfg, db: db, deps: deps, now: time.Now, log: log,
		discord: newDiscordClient(cfg)}, nil
}

// Handler protects personal and operator methods with the corresponding credentials.
func (s *Service) Handler(key ed25519.PublicKey) (string, http.Handler) {
	auth := connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			switch req.Spec().Procedure {
			case nexusv1connect.GrowthServiceLinkDiscordProcedure:
				return next(ctx, req)
			case nexusv1connect.GrowthServiceGetGrowthAnalyticsProcedure:
				if player := webauth.Session(ctx).GetPlayer().GetUuid(); player != "" && s.deps.Profile != nil {
					profile, err := s.deps.Profile(ctx, player)
					if err != nil {
						return nil, s.rpcError(ctx, err)
					}
					if !slices.Contains(profile.GetRoles(), "owner") && !slices.Contains(profile.GetRoles(), "admin") {
						return nil, connect.NewError(connect.CodePermissionDenied, errIneligible)
					}
					return next(ctx, req)
				}
				fallthrough
			case nexusv1connect.GrowthServicePublishGrowthAnnouncementProcedure,
				nexusv1connect.GrowthServiceDeleteGrowthPlayerDataProcedure:
				claims, err := s.claims(key, req.Header())
				if err != nil {
					return nil, err
				}
				if claims.Role != "admin" || claims.ServerUID != "" {
					return nil, connect.NewError(connect.CodePermissionDenied, errIneligible)
				}
			default:
				player := webauth.Session(ctx).GetPlayer().GetUuid()
				if player == "" {
					claims, err := s.claims(key, req.Header())
					if err != nil {
						return nil, err
					}
					if claims.Role != "lobby" && claims.Role != "proxy" {
						return nil, connect.NewError(connect.CodePermissionDenied, errIneligible)
					}
					if claims.ServerUID != "" && (s.deps.ValidateLobby == nil || !s.deps.ValidateLobby(ctx, claims)) {
						return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("workload credential is inactive"))
					}
					player = playerID(req.Any().(interface{ GetPlayerUuid() string }).GetPlayerUuid())
					if player == "" {
						return nil, connect.NewError(connect.CodeInvalidArgument, errInvalid)
					}
					if claims.Role == "lobby" && claims.ServerUID != "" &&
						(s.deps.PlayerOnLobby == nil || !s.deps.PlayerOnLobby(claims, player)) {
						return nil, connect.NewError(connect.CodePermissionDenied, errIneligible)
					}
				}
				player = playerID(player)
				if player == "" {
					return nil, connect.NewError(connect.CodeInvalidArgument, errInvalid)
				}
				ctx = context.WithValue(ctx, actorKey{}, player)
			}
			return next(ctx, req)
		}
	})
	return nexusv1connect.NewGrowthServiceHandler(s, connect.WithReadMaxBytes(8<<10), connect.WithInterceptors(auth))
}

func (s *Service) claims(key ed25519.PublicKey, header http.Header) (platform.Claims, error) {
	fields := strings.Fields(header.Get("Authorization"))
	if len(fields) == 2 && strings.EqualFold(fields[0], "Bearer") {
		claims, err := platform.VerifyToken(key, fields[1], s.now())
		if err == nil {
			return claims, nil
		}
	}
	return platform.Claims{}, connect.NewError(connect.CodeUnauthenticated, errors.New("valid authorization required"))
}

func actor(ctx context.Context) string {
	return ctx.Value(actorKey{}).(string)
}

func playerID(raw string) string {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return ""
	}
	return id.String()
}

func hash(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

func (s *Service) rpcError(ctx context.Context, err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, errInvalid):
		return connect.NewError(connect.CodeInvalidArgument, err)
	case errors.Is(err, errConflict):
		return connect.NewError(connect.CodeAlreadyExists, err)
	case errors.Is(err, errIneligible):
		return connect.NewError(connect.CodeFailedPrecondition, err)
	case errors.Is(err, errDisabled):
		return connect.NewError(connect.CodeUnavailable, err)
	case errors.Is(err, errRate):
		return connect.NewError(connect.CodeResourceExhausted, err)
	}
	var rpcErr *connect.Error
	if errors.As(err, &rpcErr) {
		return err
	}
	s.log.WarnContext(ctx, "growth operation failed", "error", err)
	return connect.NewError(connect.CodeUnavailable, errors.New("growth operation could not be completed"))
}

func (s *Service) grant(tx transaction, source, id, player string, coins int64, at time.Time) error {
	if coins == 0 {
		return nil
	}
	return enqueue(tx, "reward", id, player, economy.GrantRequest{PlayerUUID: player, Source: "growth." + source,
		IdempotencyKey: id, Reason: "Growth reward: " + source, Coins: coins}, at)
}

func (s *Service) GetGrowthAnalytics(ctx context.Context, req *connect.Request[v1.GetGrowthAnalyticsRequest]) (*connect.Response[v1.GetGrowthAnalyticsResponse], error) {
	now := day(s.now())
	from, err1 := time.Parse(dateFormat, req.Msg.FromDay)
	until, err2 := time.Parse(dateFormat, req.Msg.UntilDay)
	if err1 != nil || err2 != nil || !from.Before(until) || until.Sub(from) > 93*24*time.Hour || until.After(now.AddDate(0, 0, 1)) {
		return nil, s.rpcError(ctx, errInvalid)
	}
	r, err := s.db.report(ctx, from, until, now)
	if err != nil {
		return nil, s.rpcError(ctx, err)
	}
	return connect.NewResponse(&v1.GetGrowthAnalyticsResponse{Days: r.days, Revenue: r.revenue, TopGames: r.games}), nil
}
