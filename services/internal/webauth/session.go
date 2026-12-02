package webauth

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const jwtHeader = "eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9"
const sessionTTL = 30 * time.Minute

type sessionClaims struct {
	platform.Claims
	Issuer string `json:"iss"`
	Name   string `json:"name"`
}

type sessionKey struct{}

func (s *Service) setSession(header http.Header, player *v1.PlayerRef) (*v1.WebSession, error) {
	now := s.now().Truncate(time.Second)
	expires := now.Add(sessionTTL)
	claims := sessionClaims{
		Claims: platform.Claims{
			Subject: "player:" + player.Uuid, Role: "player",
			IssuedAt: now.Unix(), ExpiresAt: expires.Unix(),
		},
		Issuer: s.config.Origin, Name: player.Name,
	}
	payload, err := json.Marshal(claims)
	if err != nil {
		return nil, err
	}
	signed := jwtHeader + "." + base64.RawURLEncoding.EncodeToString(payload)
	signature := ed25519.Sign(s.config.SigningKey, []byte(signed))
	token := signed + "." + base64.RawURLEncoding.EncodeToString(signature)
	s.cookie(header, s.cookieName("nexus_session"), token, sessionTTL, http.SameSiteLaxMode)
	return &v1.WebSession{Player: player, ExpiresAt: timestamppb.New(expires)}, nil
}

func (s *Service) readSession(token string) *v1.WebSession {
	if len(token) > 2048 {
		return nil
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 || parts[0] != jwtHeader {
		return nil
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || !ed25519.Verify(s.publicKey, []byte(parts[0]+"."+parts[1]), signature) {
		return nil
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	var claims sessionClaims
	now := s.now().Unix()
	if err != nil || json.Unmarshal(payload, &claims) != nil || claims.Role != "player" ||
		claims.Issuer != s.config.Origin || claims.IssuedAt > now || claims.NotBefore > now ||
		claims.ExpiresAt <= now || claims.ExpiresAt != claims.IssuedAt+int64(sessionTTL/time.Second) {
		return nil
	}
	uuid, ok := strings.CutPrefix(claims.Subject, "player:")
	if !ok {
		return nil
	}
	player, err := normalizeTrustedPlayer(uuid, claims.Name)
	if err != nil {
		return nil
	}
	return &v1.WebSession{Player: player, ExpiresAt: timestamppb.New(time.Unix(claims.ExpiresAt, 0))}
}

func (s *Service) cookieName(name string) string {
	if s.secure {
		return "__Host-" + name
	}
	return name
}

func (s *Service) cookie(header http.Header, name, value string, duration time.Duration, sameSite http.SameSite) {
	maxAge := -1
	expires := time.Unix(1, 0)
	if duration > 0 {
		maxAge = int(duration / time.Second)
		expires = s.now().Add(duration)
	}
	cookie := &http.Cookie{
		Name: name, Value: value, MaxAge: maxAge, Expires: expires, Path: "/",
		HttpOnly: true, Secure: s.secure, SameSite: sameSite,
	}
	header.Add("Set-Cookie", cookie.String())
	header.Set("Cache-Control", "no-store")
}

func cookieValue(header http.Header, name string) string {
	request := http.Request{Header: header}
	cookie, err := request.Cookie(name)
	if err != nil {
		return ""
	}
	return cookie.Value
}

func (s *Service) sameOrigin(header http.Header) bool {
	return header.Get("Origin") == s.config.Origin
}

// Middleware exposes a verified same-origin session to mounted Connect handlers.
// Requests with explicit Authorization are left to existing service authentication.
func (s *Service) Middleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case nexusv1connect.GrowthServiceLinkDiscordProcedure:
			bucket, _ := clientBuckets(s.clientIP(r.RemoteAddr, r.Header))
			r = r.WithContext(context.WithValue(r.Context(), publicClientKey{}, bucket))
		case nexusv1connect.SocialServiceGetGuildLeaderboardProcedure,
			nexusv1connect.ProgressionServiceGetBattlePassProcedure,
			nexusv1connect.ProgressionServiceGetProgressionProfileProcedure,
			nexusv1connect.ProgressionServiceGetProgressionLeaderboardProcedure:
			if r.Header.Get("Authorization") == "" {
				bucket, _ := clientBuckets(s.clientIP(r.RemoteAddr, r.Header))
				r = r.WithContext(context.WithValue(r.Context(), publicClientKey{}, bucket))
			}
		}
		if r.Method == http.MethodPost && s.sameOrigin(r.Header) && r.Header.Get("Authorization") == "" &&
			strings.HasPrefix(r.URL.Path, "/nexus.v1.") {
			session := s.readSession(cookieValue(r.Header, s.cookieName("nexus_session")))
			if session != nil {
				w.Header().Set("Cache-Control", "no-store")
				r = r.WithContext(context.WithValue(r.Context(), sessionKey{}, session))
			}
		}
		next.ServeHTTP(w, r)
	})
}

// Session returns the verified browser session from Middleware.
func Session(ctx context.Context) *v1.WebSession {
	session, _ := ctx.Value(sessionKey{}).(*v1.WebSession)
	return session
}

// BrowserClaims authorizes the dashboard's RPCs and sets actor/viewer UUIDs from
// the verified session. A false handled result delegates to service bearer auth.
// Owners must still be checked by the control plane on every server mutation.
func BrowserClaims(ctx context.Context, req connect.AnyRequest) (claims platform.Claims, handled bool, err error) {
	if req.Header().Get("Authorization") != "" {
		return claims, false, nil
	}
	session := Session(ctx)
	player := session.GetPlayer().GetUuid()
	claims.Role = "anonymous"
	if player != "" {
		claims = platform.Claims{Role: "player", Subject: "player:" + player, ExpiresAt: session.ExpiresAt.Seconds}
	}
	denied := rpcError(connect.CodeUnauthenticated, "sign in to continue")
	if player != "" {
		denied = rpcError(connect.CodePermissionDenied, "this action is unavailable to web players")
	}
	switch req.Spec().Procedure {
	case nexusv1connect.MatchmakingServiceGetQueuesProcedure, nexusv1connect.PlayerServiceLeaderboardProcedure:
		return claims, true, nil
	}
	switch msg := req.Any().(type) {
	case *v1.ListServersRequest:
		if msg.OwnerUuid == "" || msg.PublicOnly {
			msg.PublicOnly, msg.OwnerUuid, msg.ViewerUuid = true, "", ""
		} else if player == "" {
			return claims, true, denied
		} else {
			msg.OwnerUuid, msg.ViewerUuid = player, player
		}
		return claims, true, nil
	}
	if player == "" {
		return claims, true, denied
	}
	switch msg := req.Any().(type) {
	case *v1.CreateServerRequest:
		msg.ActorUuid = player
	case *v1.UpdateServerRequest:
		msg.ActorUuid = player
	case *v1.StartServerRequest:
		msg.ActorUuid = player
	case *v1.StopServerRequest:
		msg.ActorUuid = player
	case *v1.DeleteServerRequest:
		msg.ActorUuid = player
	case *v1.AddCustomDomainRequest:
		msg.ActorUuid = player
	case *v1.ListTemplatesRequest:
		msg.ViewerUuid, msg.PlayerCreatableOnly = player, true
	case *v1.GetProfileRequest:
		msg.Uuid = player
	case *v1.GetStatsRequest:
		msg.Uuid = player
	case *v1.GetHostingRequest, *v1.SetHostedPluginRequest, *v1.GetHostingConsoleRequest, *v1.RunHostingCommandRequest,
		*v1.ListHostingSnapshotsRequest, *v1.ChangeHostingSnapshotRequest, *v1.DownloadHostingSnapshotRequest,
		*v1.BeginHostingUploadRequest, *v1.ImportHostingUploadRequest:
		// Hosting derives its actor exclusively from the verified session subject.
	case *v1.SetPlayerRolesRequest, *v1.ListStaffRequest:
		// The control plane authorizes these against the session's own roles and the role grant matrix.
	default:
		return claims, true, denied
	}
	return claims, true, nil
}

// FilterBrowserResponse removes internal routes and private metadata from browser
// responses. The control plane invokes this only after BrowserClaims handles a call.
// Pending custom-domain claims are kept only for the server's owner and admins.
func FilterBrowserResponse(req connect.AnyRequest, response connect.AnyResponse) {
	player := browserActor(req.Any())
	switch msg := response.Any().(type) {
	case *v1.ListServersResponse:
		list, ok := req.Any().(*v1.ListServersRequest)
		if !ok {
			return
		}
		for i, server := range msg.Servers {
			if list.PublicOnly {
				msg.Servers[i] = publicServer(server)
			} else {
				msg.Servers[i] = privateServer(server, player)
			}
		}
	case *v1.CreateServerResponse:
		msg.Server = privateServer(msg.Server, player)
	case *v1.UpdateServerResponse:
		msg.Server = privateServer(msg.Server, player)
	case *v1.StartServerResponse:
		msg.Server = privateServer(msg.Server, player)
	case *v1.StopServerResponse:
		msg.Server = privateServer(msg.Server, player)
	}
}

// browserActor returns the session player that BrowserClaims wrote into the request.
func browserActor(request any) string {
	switch msg := request.(type) {
	case *v1.ListServersRequest:
		return msg.OwnerUuid
	case interface{ GetActorUuid() string }:
		return msg.GetActorUuid()
	}
	return ""
}

// privateServer removes the pod address and, unless the player manages the
// server, its pending custom-domain claims.
func privateServer(server *v1.Server, player string) *v1.Server {
	if server == nil {
		return nil
	}
	manages := player != "" && (server.OwnerUuid == player || slices.Contains(server.AdminMemberUuids, player))
	if server.Address == nil && (manages || len(server.PendingDomains) == 0) {
		return server
	}
	clean := proto.CloneOf(server)
	clean.Address = nil
	if !manages {
		clean.PendingDomains = nil
	}
	return clean
}

// overQuotaTag marks a server paused by its owner's plan. It is the only tag
// public projections keep, so directories can explain why a world is asleep.
const overQuotaTag = "over-quota"

func publicServer(server *v1.Server) *v1.Server {
	if server == nil {
		return nil
	}
	public := &v1.Server{
		Id: server.Id, Slug: server.Slug, DisplayName: server.DisplayName,
		Description: server.Description, Kind: server.Kind, GameType: server.GameType,
		Visibility: server.Visibility, Hostnames: server.Hostnames, Phase: server.Phase,
		GameState: server.GameState, Region: server.Region,
		OnlinePlayers: server.OnlinePlayers, MaxPlayers: server.MaxPlayers,
	}
	if slices.Contains(server.Tags, overQuotaTag) {
		public.Tags = []string{overQuotaTag}
	}
	return public
}
