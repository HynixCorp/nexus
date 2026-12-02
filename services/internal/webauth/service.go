// Package webauth implements Nexus player authentication for the web dashboard.
package webauth

import (
	"context"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/bedrock"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	linkAlphabet   = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
	linkTTL        = 5 * time.Minute
	linkProof      = "link:v2:"
	lobbyLinkLimit = 60
	oauthTTL       = 10 * time.Minute
)

var playerName = regexp.MustCompile(`^[A-Za-z0-9_]{1,16}$`)

// Config configures browser origin, JWT signing, upstreams and challenge storage.
type Config struct {
	// TrustedProxyCIDRs lists, comma-separated, the reverse proxies that append
	// or replace X-Forwarded-For: CIDRs, IP addresses, or DNS names (such as a
	// headless Service selecting exactly the proxy pods) re-resolved every 30s.
	TrustedProxyCIDRs string
	// Logger receives configuration warnings; nil uses slog.Default.
	Logger *slog.Logger
	// ValidateLinkIssuer checks the backing workload for scoped lobby tokens.
	ValidateLinkIssuer func(context.Context, platform.Claims) bool
	// PlayerOnLobby checks that the proxy currently places the player on the issuing lobby.
	PlayerOnLobby                            func(platform.Claims, string) bool
	Origin                                   string
	SigningKey                               ed25519.PrivateKey
	ServiceKey                               ed25519.PublicKey
	MicrosoftClientID, MicrosoftClientSecret string
	Store                                    ChallengeStore
	HTTPClient                               *http.Client
	Endpoints                                Endpoints
}

// ConfigFromEnv reads web settings; signing and service keys are supplied by the control plane.
func ConfigFromEnv(signingKey ed25519.PrivateKey, serviceKey ed25519.PublicKey, store ChallengeStore) Config {
	return Config{
		TrustedProxyCIDRs: os.Getenv("NEXUS_WEB_TRUSTED_PROXY_CIDRS"),
		Origin:            os.Getenv("NEXUS_WEB_ORIGIN"), SigningKey: signingKey, ServiceKey: serviceKey, Store: store,
		MicrosoftClientID:     os.Getenv("NEXUS_MICROSOFT_CLIENT_ID"),
		MicrosoftClientSecret: os.Getenv("NEXUS_MICROSOFT_CLIENT_SECRET"),
	}
}

// Service serves web authentication and exposes player sessions to the control plane.
type Service struct {
	proxies       *proxySet
	forwardWarned atomic.Int64
	log           *slog.Logger
	config        Config
	publicKey     ed25519.PublicKey
	client        *http.Client
	endpoints     Endpoints
	secure        bool
	now           func() time.Time
}

// New validates the auth configuration and creates a service.
func New(config Config) (*Service, error) {
	origin, err := url.Parse(config.Origin)
	if err != nil || origin.Hostname() == "" || origin.User != nil ||
		config.Origin != origin.Scheme+"://"+origin.Host {
		return nil, errors.New("NEXUS_WEB_ORIGIN must be an origin with no path")
	}
	secure := origin.Scheme == "https"
	ip := net.ParseIP(origin.Hostname())
	if !secure && (origin.Scheme != "http" || (origin.Hostname() != "localhost" && !ip.IsLoopback())) {
		return nil, errors.New("NEXUS_WEB_ORIGIN requires HTTPS outside loopback")
	}
	if len(config.SigningKey) != ed25519.PrivateKeySize || len(config.ServiceKey) != ed25519.PublicKeySize || config.Store == nil {
		return nil, errors.New("web auth requires Ed25519 signing and service keys and a challenge store")
	}
	if (config.MicrosoftClientID == "") != (config.MicrosoftClientSecret == "") {
		return nil, errors.New("provide both Microsoft credentials to enable Microsoft sign-in")
	}
	client := http.Client{Timeout: 10 * time.Second}
	if config.HTTPClient != nil {
		client = *config.HTTPClient
	}
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	log := config.Logger
	if log == nil {
		log = slog.Default()
	}
	proxies, err := parseProxies(config.TrustedProxyCIDRs, systemResolver, log)
	if err != nil {
		return nil, err
	}
	if len(proxies.hosts) > 0 {
		proxies.refreshing = true
		proxies.refresh(time.Now())
	}
	return &Service{proxies: proxies, log: log,
		config: config, publicKey: config.SigningKey.Public().(ed25519.PublicKey),
		client: &client, endpoints: config.Endpoints.withDefaults(), secure: secure, now: time.Now,
	}, nil
}

// Handler returns the Connect mount path and handler.
func (s *Service) Handler() (string, http.Handler) {
	return nexusv1connect.NewAuthServiceHandler(s, connect.WithReadMaxBytes(16<<10))
}

func (s *Service) redirectURI() string { return s.config.Origin + "/auth/microsoft/callback" }

// BeginMicrosoftLogin starts a short-lived, browser-bound PKCE flow.
func (s *Service) BeginMicrosoftLogin(ctx context.Context, req *connect.Request[v1.BeginMicrosoftLoginRequest]) (*connect.Response[v1.BeginMicrosoftLoginResponse], error) {
	if !s.sameOrigin(req.Header()) {
		return nil, originError()
	}
	if s.config.MicrosoftClientID == "" {
		return nil, rpcError(connect.CodeFailedPrecondition, "Microsoft sign-in is disabled")
	}
	if err := s.clientLimit(ctx, "oauth", req.Peer().Addr, req.Header()); err != nil {
		return nil, err
	}
	if err := s.limit(ctx, "oauth", time.Minute, 120); err != nil {
		return nil, err
	}
	state, verifier, browser := randomProof(), randomProof(), randomProof()
	now := s.now()
	ok, err := s.config.Store.Put(ctx, s.proofKey("oauth:", state+browser), []byte(verifier), now, now.Add(oauthTTL))
	if err != nil || !ok {
		return nil, storageError()
	}
	params := url.Values{
		"client_id": {s.config.MicrosoftClientID}, "redirect_uri": {s.redirectURI()},
		"response_type": {"code"}, "scope": {xboxScope}, "state": {state},
		"code_challenge_method": {"S256"}, "code_challenge": {digest(verifier)},
	}
	response := connect.NewResponse(&v1.BeginMicrosoftLoginResponse{AuthorizationUrl: s.endpoints.Authorize + "?" + params.Encode()})
	s.cookie(response.Header(), s.cookieName("nexus_oauth"), browser, oauthTTL, http.SameSiteLaxMode)
	return response, nil
}

// CompleteMicrosoftLogin exchanges the authorization code for a Minecraft identity.
func (s *Service) CompleteMicrosoftLogin(ctx context.Context, req *connect.Request[v1.CompleteMicrosoftLoginRequest]) (*connect.Response[v1.CompleteMicrosoftLoginResponse], error) {
	if !s.sameOrigin(req.Header()) {
		return nil, originError()
	}
	browser := cookieValue(req.Header(), s.cookieName("nexus_oauth"))
	state, code := req.Msg.State, req.Msg.Code
	invalid := rpcError(connect.CodeUnauthenticated, "sign-in expired or invalid, please start again")
	if len(browser) != 43 || len(state) != 43 || code == "" || len(code) > 8192 {
		return nil, invalid
	}
	verifier, err := s.config.Store.Take(ctx, s.proofKey("oauth:", state+browser), s.now())
	if err != nil {
		return nil, storageError()
	}
	if verifier == nil {
		return nil, invalid
	}
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	player, err := s.minecraftPlayer(ctx, code, string(verifier))
	if err != nil {
		var provider providerError
		if errors.As(err, &provider) && provider.status >= 400 && provider.status < 500 && provider.status != http.StatusTooManyRequests {
			return nil, rpcError(connect.CodeUnauthenticated, "Microsoft, Xbox, or Minecraft rejected sign-in. Check that the account has a Java Edition profile.")
		}
		return nil, rpcError(connect.CodeUnavailable, "the sign-in provider did not return a usable profile")
	}
	response := connect.NewResponse(&v1.CompleteMicrosoftLoginResponse{})
	response.Msg.Session, err = s.setSession(response.Header(), player)
	s.cookie(response.Header(), s.cookieName("nexus_oauth"), "", 0, http.SameSiteLaxMode)
	return response, err
}

type linkChallenge struct {
	Player *v1.PlayerRef
	Issuer string
}

// CreateLinkCode issues an in-game link code to a bound lobby or trusted proxy.
func (s *Service) CreateLinkCode(ctx context.Context, req *connect.Request[v1.CreateLinkCodeRequest]) (*connect.Response[v1.CreateLinkCodeResponse], error) {
	bearer := strings.Fields(req.Header().Get("Authorization"))
	if len(bearer) != 2 || !strings.EqualFold(bearer[0], "Bearer") {
		return nil, rpcError(connect.CodeUnauthenticated, "a service bearer token is required")
	}
	claims, err := platform.VerifyToken(s.config.ServiceKey, bearer[1], s.now())
	if err != nil {
		return nil, rpcError(connect.CodeUnauthenticated, "invalid service bearer token")
	}
	if claims.Role != "lobby" && claims.Role != "proxy" {
		return nil, rpcError(connect.CodePermissionDenied, "only lobbies and proxies can issue codes")
	}
	if claims.Role == "lobby" && (claims.ServerUID == "" || s.config.ValidateLinkIssuer == nil || !s.config.ValidateLinkIssuer(ctx, claims)) {
		return nil, rpcError(connect.CodeUnauthenticated, "lobby credential has no active MinecraftServer")
	}
	player, err := normalizeTrustedPlayer(req.Msg.Player.GetUuid(), req.Msg.Player.GetName())
	if err != nil {
		return nil, rpcError(connect.CodeInvalidArgument, "a valid Minecraft player is required")
	}
	if claims.Role == "lobby" {
		if s.config.PlayerOnLobby == nil || !s.config.PlayerOnLobby(claims, player.Uuid) {
			return nil, rpcError(connect.CodePermissionDenied, "player is not on this lobby")
		}
		if err := s.limit(ctx, "link-issue-lobby:"+claims.Subject, time.Minute, lobbyLinkLimit); err != nil {
			return nil, err
		}
	}
	if err := s.limit(ctx, "link-issue:"+player.Uuid, linkTTL, 1); err != nil {
		return nil, err
	}
	value, err := json.Marshal(linkChallenge{Player: player, Issuer: claims.Subject})
	if err != nil {
		return nil, storageError()
	}
	now := s.now()
	expires := now.Add(linkTTL)
	for range 8 {
		var code [6]byte
		rand.Read(code[:])
		for i, n := range code {
			code[i] = linkAlphabet[n&31]
		}
		stored, err := s.config.Store.Put(ctx, s.proofKey(linkProof, string(code[:])), value, now, expires)
		if err != nil {
			return nil, storageError()
		}
		if stored {
			response := connect.NewResponse(&v1.CreateLinkCodeResponse{Code: string(code[:]), ExpiresAt: timestamppb.New(expires)})
			response.Header().Set("Cache-Control", "no-store")
			return response, nil
		}
	}
	return nil, storageError()
}

// RedeemLinkCode atomically consumes a code and creates a browser session.
func (s *Service) RedeemLinkCode(ctx context.Context, req *connect.Request[v1.RedeemLinkCodeRequest]) (*connect.Response[v1.RedeemLinkCodeResponse], error) {
	if !s.sameOrigin(req.Header()) {
		return nil, originError()
	}
	if err := s.clientLimit(ctx, "link-redeem", req.Peer().Addr, req.Header()); err != nil {
		return nil, err
	}
	code := strings.ToUpper(strings.TrimSpace(req.Msg.Code))
	if len(code) != 6 || strings.Trim(code, linkAlphabet) != "" {
		return nil, rpcError(connect.CodeInvalidArgument, "enter a six-character link code")
	}
	if err := s.limit(ctx, "link-redeem", time.Minute, 60); err != nil {
		return nil, err
	}
	value, err := s.config.Store.Take(ctx, s.proofKey(linkProof, code), s.now())
	if err != nil {
		return nil, storageError()
	}
	var challenge linkChallenge
	if value == nil || json.Unmarshal(value, &challenge) != nil || challenge.Player == nil {
		return nil, rpcError(connect.CodeUnauthenticated, "link code expired or invalid")
	}
	response := connect.NewResponse(&v1.RedeemLinkCodeResponse{})
	response.Msg.Session, err = s.setSession(response.Header(), challenge.Player)
	if err == nil {
		s.log.InfoContext(ctx, "browser session created from link code", "player", challenge.Player.Uuid, "issuer", challenge.Issuer)
	}
	return response, err
}

// GetSession reports the current browser identity and available sign-in options.
func (s *Service) GetSession(ctx context.Context, req *connect.Request[v1.GetSessionRequest]) (*connect.Response[v1.GetSessionResponse], error) {
	if !s.sameOrigin(req.Header()) {
		return nil, originError()
	}
	response := connect.NewResponse(&v1.GetSessionResponse{Session: Session(ctx), MicrosoftEnabled: s.config.MicrosoftClientID != ""})
	response.Header().Set("Cache-Control", "no-store")
	return response, nil
}

// Logout clears the session and any pending browser login.
func (s *Service) Logout(_ context.Context, req *connect.Request[v1.LogoutRequest]) (*connect.Response[v1.LogoutResponse], error) {
	if !s.sameOrigin(req.Header()) {
		return nil, originError()
	}
	response := connect.NewResponse(&v1.LogoutResponse{})
	for _, name := range []string{"nexus_session", "nexus_oauth"} {
		s.cookie(response.Header(), s.cookieName(name), "", 0, http.SameSiteLaxMode)
	}
	return response, nil
}

// ResolveMinecraftPlayer finds a Java Edition UUID by exact player name.
func (s *Service) ResolveMinecraftPlayer(ctx context.Context, req *connect.Request[v1.ResolveMinecraftPlayerRequest]) (*connect.Response[v1.ResolveMinecraftPlayerResponse], error) {
	session := Session(ctx)
	if session == nil {
		return nil, rpcError(connect.CodeUnauthenticated, "sign in to continue")
	}
	name := strings.TrimSpace(req.Msg.Name)
	if !playerName.MatchString(name) {
		return nil, rpcError(connect.CodeInvalidArgument, "enter a valid Minecraft name")
	}
	if err := s.limit(ctx, "lookup:"+session.Player.Uuid, time.Minute, 15); err != nil {
		return nil, err
	}
	player, err := s.readPlayer(ctx, s.endpoints.PlayerLookup+url.PathEscape(name), "")
	if err != nil {
		var provider providerError
		if errors.As(err, &provider) && (provider.status == http.StatusNotFound || provider.status == http.StatusNoContent) {
			return nil, rpcError(connect.CodeNotFound, "Minecraft player not found")
		}
		return nil, rpcError(connect.CodeUnavailable, "Minecraft player lookup is unavailable")
	}
	return connect.NewResponse(&v1.ResolveMinecraftPlayerResponse{Player: player}), nil
}

func (s *Service) limit(ctx context.Context, key string, window time.Duration, max int) error {
	ok, err := s.config.Store.Allow(ctx, "limit:"+key, s.now(), window, max)
	if err != nil {
		return storageError()
	}
	if !ok {
		return rpcError(connect.CodeResourceExhausted, "too many attempts, please wait before retrying")
	}
	return nil
}

func normalizePlayer(id, name string) (*v1.PlayerRef, error) {
	if !playerName.MatchString(name) {
		return nil, errors.New("invalid Minecraft profile")
	}
	return normalizeTrustedPlayer(id, name)
}

func normalizeTrustedPlayer(id, name string) (*v1.PlayerRef, error) {
	playerID, err := uuid.Parse(id)
	if err != nil || playerID == uuid.Nil || !bedrock.ValidPlayerName(name) ||
		!playerName.MatchString(name) && !bedrock.UnlinkedID(playerID) {
		return nil, errors.New("invalid Minecraft profile")
	}
	return &v1.PlayerRef{Uuid: playerID.String(), Name: name}, nil
}

func randomProof() string {
	value := make([]byte, 32)
	rand.Read(value)
	return base64.RawURLEncoding.EncodeToString(value)
}

func digest(value string) string {
	sum := sha256.Sum256([]byte(value))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func (s *Service) proofKey(prefix, value string) string {
	mac := hmac.New(sha256.New, s.config.SigningKey.Seed())
	mac.Write([]byte(prefix + value))
	return prefix + base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

func rpcError(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}

func originError() error {
	return rpcError(connect.CodePermissionDenied, "browser origin is not allowed")
}

func storageError() error {
	return rpcError(connect.CodeUnavailable, "sign-in is temporarily unavailable")
}
