package social

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/moderation"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	eventSubject = "nexus.social.event"
	eventTTL     = time.Minute
	rateWindow   = time.Minute
)

// Directory resolves Minecraft profiles and current KV locations and applies
// the control plane's server access rules.
type Directory interface {
	Lookup(context.Context, string) (*v1.PlayerRef, error)
	Location(string) *v1.PlayerLocation
	Locations() (map[string]*v1.PlayerLocation, bool)
	Server(context.Context, string, []string) (game string, accessible, joinable bool, err error)
}

// Parties exposes the same party state and queue used by legacy lobby clients.
type Parties interface {
	Read(context.Context, func(PartyTransaction) error) error
	Write(context.Context, func(PartyTransaction) error) error
	Enqueue(context.Context, *v1.EnqueueRequest) (*v1.EnqueueResponse, error)
	HasAssignment(context.Context, string) (bool, error)
}

// PartyTransaction updates the control-plane party roster and its event outbox atomically.
type PartyTransaction interface {
	For(player string) (*v1.Party, error)
	ByID(string) (*v1.Party, error)
	Invitations(player string, now time.Time) ([]*v1.SocialInvitation, error)
	Invite(group string, sender, target *v1.PlayerRef, expires time.Time) error
	RemoveInvite(group, player string) error
	Set(previous, next *v1.Party, now time.Time) error
	Emit(subject string, event *v1.SocialEvent) error
}

// Publisher delivers social notifications on the core NATS bus.
type Publisher interface {
	Publish(context.Context, string, []byte) error
}

// Dependencies are the social service's existing platform integrations.
type Dependencies struct {
	Directory     Directory
	Parties       Parties
	Muted         func(ctx context.Context, player, server string, now time.Time) (bool, error)
	SupporterRank func(ctx context.Context, player string) (string, error)
	ValidateLobby func(context.Context, platform.Claims) bool
	// PaperGuildTags authorizes an entire batch of player IDs for one bound workload.
	PaperGuildTags func(context.Context, platform.Claims, []string) bool
	Logger         *slog.Logger
}

// Service implements SocialService.
type Service struct {
	store       Store
	cfg         Config
	deps        Dependencies
	log         *slog.Logger
	wake        chan struct{}
	now         func() time.Time
	publicReads webauth.PublicReadLimiter
}

// New creates a social service backed by the selected store.
func New(store Store, cfg Config, deps Dependencies) (*Service, error) {
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	log := deps.Logger
	if log == nil {
		log = slog.Default()
	}
	return &Service{store: store, cfg: cfg, deps: deps, log: log, wake: make(chan struct{}, 1), now: time.Now}, nil
}

type identityKey struct{}

func identity(ctx context.Context) platform.Claims {
	claims, _ := ctx.Value(identityKey{}).(platform.Claims)
	return claims
}

func rpcError(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}

func invalid(message string) error      { return rpcError(connect.CodeInvalidArgument, message) }
func denied(message string) error       { return rpcError(connect.CodePermissionDenied, message) }
func missing(message string) error      { return rpcError(connect.CodeNotFound, message) }
func precondition(message string) error { return rpcError(connect.CodeFailedPrecondition, message) }
func exhausted(message string) error    { return rpcError(connect.CodeResourceExhausted, message) }

func playerID(raw string) (string, error) {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return "", invalid("a valid player UUID is required")
	}
	return id.String(), nil
}

func (s *Service) actor(ctx context.Context, raw string) (*v1.PlayerRef, error) {
	claims := identity(ctx)
	if claims.Role == "player" {
		return webauth.Session(ctx).GetPlayer(), nil
	}
	id, err := playerID(raw)
	if err != nil {
		return nil, err
	}
	location := s.deps.Directory.Location(id)
	if location == nil ||
		claims.Role == "proxy" && claims.Subject != "proxy:*" && claims.Subject != "proxy:"+location.ProxyId ||
		claims.Role == "lobby" && claims.Subject != "server:"+location.ServerId {
		return nil, denied("the player is not connected to this service")
	}
	return location.Player, nil
}

var minecraftName = regexp.MustCompile("^[A-Za-z0-9_]{1,16}$")

func (s *Service) target(ctx context.Context, raw string) (*v1.PlayerRef, error) {
	if id, err := playerID(raw); err == nil {
		raw = id
	} else if !minecraftName.MatchString(raw) {
		return nil, invalid("a Minecraft UUID or username is required")
	}
	player, err := s.deps.Directory.Lookup(ctx, raw)
	if err != nil {
		return nil, err
	}
	if player == nil {
		return nil, missing("player was not found")
	}
	return player, nil
}

// Handler mounts SocialService with service credentials or verified same-origin web sessions.
func (s *Service) Handler(publicKey ed25519.PublicKey) (string, http.Handler) {
	return nexusv1connect.NewSocialServiceHandler(s, connect.WithReadMaxBytes(64<<10),
		connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
			return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
				ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
				defer cancel()
				claims, err := s.authorize(ctx, req, publicKey)
				if err != nil {
					return nil, err
				}
				if req.Spec().Procedure == nexusv1connect.SocialServiceGetGuildLeaderboardProcedure &&
					req.Header().Get("Authorization") == "" {
					if err := s.publicReads.Allow(ctx, req.Peer().Addr, s.now()); err != nil {
						return nil, err
					}
				}
				reply, err := next(context.WithValue(ctx, identityKey{}, claims), req)
				return reply, s.responseError(ctx, err)
			}
		})))
}

func (s *Service) authorize(ctx context.Context, req connect.AnyRequest, publicKey ed25519.PublicKey) (platform.Claims, error) {
	var claims platform.Claims
	if req.Header().Get("Authorization") == "" {
		if webauth.Session(ctx).GetPlayer().GetUuid() != "" {
			return platform.Claims{Role: "player"}, nil
		}
		if req.Spec().Procedure == nexusv1connect.SocialServiceGetGuildLeaderboardProcedure {
			return claims, nil
		}
	}
	bearer := strings.Fields(req.Header().Get("Authorization"))
	if len(bearer) != 2 || !strings.EqualFold(bearer[0], "bearer") {
		return claims, rpcError(connect.CodeUnauthenticated, "sign in to continue")
	}
	if req.Spec().Procedure == nexusv1connect.SocialServiceGetSocialEvidenceProcedure {
		claims, err := moderation.VerifyEvidenceReader(publicKey, bearer[1], s.now())
		if err != nil {
			return claims, denied("a direct staff credential is required")
		}
		return claims, nil
	}
	claims, err := platform.VerifyToken(publicKey, bearer[1], s.now())
	if err != nil {
		return claims, rpcError(connect.CodeUnauthenticated, "invalid bearer token")
	}
	if req.Spec().Procedure == nexusv1connect.SocialServiceGetGuildTagsProcedure && claims.ServerUID != "" &&
		(claims.Role == "server" || claims.Role == "lobby") {
		ids := req.Any().(*v1.GetGuildTagsRequest).GetPlayerUuids()
		if len(ids) > 200 {
			return claims, invalid("up to 200 player UUIDs are allowed")
		}
		for i, raw := range ids {
			id, err := playerID(raw)
			if err != nil {
				return claims, err
			}
			ids[i] = id
		}
		if s.deps.PaperGuildTags != nil && s.deps.PaperGuildTags(ctx, claims, ids) {
			return claims, nil
		}
		return claims, denied("guild tags are limited to players on this server")
	}
	switch claims.Role {
	case "proxy", "admin":
		if claims.ServerUID == "" {
			return claims, nil
		}
	case "lobby":
		if claims.ServerUID == "" || s.deps.ValidateLobby != nil && s.deps.ValidateLobby(ctx, claims) {
			return claims, nil
		}
	}
	return claims, denied("service credential cannot access social data")
}

func (s *Service) responseError(ctx context.Context, err error) error {
	var rpcErr *connect.Error
	if err == nil || errors.As(err, &rpcErr) {
		return err
	}
	switch {
	case errors.Is(err, context.Canceled):
		return rpcError(connect.CodeCanceled, "request canceled")
	case errors.Is(err, context.DeadlineExceeded):
		return rpcError(connect.CodeDeadlineExceeded, "request deadline exceeded")
	default:
		s.log.ErrorContext(ctx, "social RPC failed", "error", err)
		return rpcError(connect.CodeInternal, "social service failed")
	}
}

func (s *Service) update(ctx context.Context, apply func(transaction) error) error {
	err := s.store.write(ctx, apply)
	if err == nil {
		select {
		case s.wake <- struct{}{}:
		default:
		}
	}
	return err
}

func newEvent(now time.Time, kind v1.SocialEventKind, actor *v1.PlayerRef, targets ...string) *v1.SocialEvent {
	return &v1.SocialEvent{Id: uuid.NewString(), Kind: kind, Actor: actor, RecipientUuids: targets, CreatedAt: timestamppb.New(now)}
}

func (s *Service) addEvent(tx transaction, event *v1.SocialEvent) error {
	if len(event.RecipientUuids) == 0 {
		return nil
	}
	return queue(tx, event, event.CreatedAt.AsTime().Add(eventTTL))
}

func readSettings(tx transaction, player string) (*v1.SocialSettings, error) {
	settings, found, err := load[*v1.SocialSettings](tx, key{"settings", player, ""})
	if err != nil {
		return nil, err
	}
	if !found {
		yes := true
		settings = &v1.SocialSettings{FriendRequests: v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE,
			PrivateMessages: v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE, FriendNotifications: &yes}
	}
	return settings, nil
}

func (s *Service) UpdateSocialSettings(ctx context.Context, req *connect.Request[v1.UpdateSocialSettingsRequest]) (*connect.Response[v1.UpdateSocialSettingsResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	input := req.Msg.Settings
	if input == nil ||
		!slices.Contains([]v1.SocialPrivacy{0, v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE, v1.SocialPrivacy_SOCIAL_PRIVACY_NOBODY}, input.FriendRequests) ||
		input.PrivateMessages < 0 || input.PrivateMessages > v1.SocialPrivacy_SOCIAL_PRIVACY_NOBODY {
		return nil, invalid("invalid social settings")
	}
	reply := &v1.UpdateSocialSettingsResponse{}
	err = s.update(ctx, func(tx transaction) error {
		reply.Settings, err = readSettings(tx, actor.Uuid)
		if err != nil {
			return err
		}
		if input.FriendRequests != 0 {
			reply.Settings.FriendRequests = input.FriendRequests
		}
		if input.PrivateMessages != 0 {
			reply.Settings.PrivateMessages = input.PrivateMessages
		}
		if input.FriendNotifications != nil {
			reply.Settings.FriendNotifications = input.FriendNotifications
		}
		return save(tx, key{"settings", actor.Uuid, ""}, reply.Settings, time.Time{})
	})
	return connect.NewResponse(reply), err
}

func allowRate(tx transaction, player, action string, now time.Time, window time.Duration, limit int) error {
	k := key{"rate", player, action}
	attempts, _, err := load[[]time.Time](tx, k)
	if err != nil {
		return err
	}
	attempts = slices.DeleteFunc(attempts, func(at time.Time) bool { return !at.After(now.Add(-window)) })
	if len(attempts) >= limit {
		return exhausted("too many social actions, try again shortly")
	}
	return save(tx, k, append(attempts, now), now.Add(window))
}

func validText(raw string, size int) bool {
	return len(raw) <= size && !strings.ContainsAny(raw, "\x00\r\n")
}

func (s *Service) checkChat(ctx context.Context, actor *v1.PlayerRef, text string) error {
	if strings.TrimSpace(text) == "" || !validText(text, 512) {
		return invalid("enter a message of at most 512 bytes")
	}
	server := s.deps.Directory.Location(actor.Uuid).GetServerId()
	muted, err := s.deps.Muted(ctx, actor.Uuid, server, s.now())
	if err != nil {
		return err
	}
	if muted {
		return denied("you are muted")
	}
	return nil
}

func blocked(tx transaction, a, b string) (bool, error) {
	_, found, err := tx.get(key{"block", a, b})
	if err != nil || found {
		return found, err
	}
	_, found, err = tx.get(key{"block", b, a})
	return found, err
}
