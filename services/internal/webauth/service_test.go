package webauth

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

const testOrigin = "http://localhost:5173"
const playerUUID = "ccba4472-4195-4d74-9b56-39c692e4acf5"

func testService(t *testing.T, upstream string) (*Service, ed25519.PrivateKey) {
	t.Helper()
	key := ed25519.NewKeyFromSeed(make([]byte, 32))
	s, err := New(Config{
		Origin: testOrigin, SigningKey: key, ServiceKey: key.Public().(ed25519.PublicKey), Store: NewMemoryStore(),
		MicrosoftClientID: "client", MicrosoftClientSecret: "secret",
		Endpoints: Endpoints{
			Authorize: upstream + "/authorize", Token: upstream + "/token", Xbox: upstream + "/xbox",
			XSTS: upstream + "/xsts", MinecraftLogin: upstream + "/minecraft", MinecraftProfile: upstream + "/profile",
			PlayerLookup: upstream + "/lookup/",
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	return s, key
}

func authClient(t *testing.T, s *Service) nexusv1connect.AuthServiceClient {
	t.Helper()
	mux := http.NewServeMux()
	mux.Handle(s.Handler())
	server := httptest.NewServer(s.Middleware(mux))
	t.Cleanup(server.Close)
	client := server.Client()
	client.Jar, _ = cookiejar.New(nil)
	return nexusv1connect.NewAuthServiceClient(client, server.URL, connect.WithInterceptors(
		connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
			return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
				if req.Header().Get("Origin") == "" {
					req.Header().Set("Origin", testOrigin)
				}
				return next(ctx, req)
			}
		}),
	))
}

func TestMicrosoftLogin(t *testing.T) {
	cases := []struct {
		name, failingPath string
		status            int
		code              connect.Code
	}{
		{name: "complete"},
		{name: "invalid code", failingPath: "/token", status: 400, code: connect.CodeUnauthenticated},
		{name: "no Xbox account", failingPath: "/xsts", status: 401, code: connect.CodeUnauthenticated},
		{name: "no Java profile", failingPath: "/profile", status: 404, code: connect.CodeUnauthenticated},
		{name: "provider interruption", failingPath: "/minecraft", status: 503, code: connect.CodeUnavailable},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var challenge atomic.Value
			paths := make(chan string, 8)
			provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				paths <- r.URL.Path
				if r.URL.Path == tc.failingPath {
					w.WriteHeader(tc.status)
					return
				}
				var payload map[string]any
				if r.Header.Get("Content-Type") == "application/json" {
					if err := json.NewDecoder(r.Body).Decode(&payload); err != nil {
						t.Error(err)
					}
				}
				switch r.URL.Path {
				case "/token":
					if digest(r.FormValue("code_verifier")) != challenge.Load() ||
						r.FormValue("code") != "issued-code" || r.FormValue("client_secret") != "secret" ||
						r.FormValue("redirect_uri") != testOrigin+"/auth/microsoft/callback" {
						t.Error("unexpected token form or PKCE verifier")
					}
					fmt.Fprint(w, `{"access_token":"msa"}`)
				case "/xbox":
					properties, _ := payload["Properties"].(map[string]any)
					if properties["RpsTicket"] != "d=msa" || payload["RelyingParty"] != "http://auth.xboxlive.com" {
						t.Error("unexpected Xbox exchange")
					}
					fmt.Fprint(w, `{"Token":"xbox-user"}`)
				case "/xsts":
					properties, _ := payload["Properties"].(map[string]any)
					if fmt.Sprint(properties["UserTokens"]) != "[xbox-user]" || properties["SandboxId"] != "RETAIL" ||
						payload["RelyingParty"] != "rp://api.minecraftservices.com/" {
						t.Error("unexpected XSTS exchange")
					}
					fmt.Fprint(w, `{"Token":"xsts","DisplayClaims":{"xui":[{"uhs":"identity"}]}}`)
				case "/minecraft":
					if payload["identityToken"] != "XBL3.0 x=identity;xsts" {
						t.Error("unexpected Minecraft identity token")
					}
					fmt.Fprint(w, `{"access_token":"minecraft-token"}`)
				case "/profile":
					if r.Header.Get("Authorization") != "Bearer minecraft-token" {
						t.Error("missing Minecraft bearer token")
					}
					fmt.Fprint(w, `{"id":"ccba447241954d749b5639c692e4acf5","name":"PlayerName"}`)
				default:
					t.Errorf("unexpected upstream path %s", r.URL.Path)
					w.WriteHeader(404)
				}
			}))
			defer provider.Close()
			s, _ := testService(t, provider.URL)
			client := authClient(t, s)
			ctx := t.Context()
			begin, err := client.BeginMicrosoftLogin(ctx, connect.NewRequest(&v1.BeginMicrosoftLoginRequest{}))
			if err != nil {
				t.Fatal(err)
			}
			authURL, err := url.Parse(begin.Msg.AuthorizationUrl)
			if err != nil {
				t.Fatal(err)
			}
			query := authURL.Query()
			challenge.Store(query.Get("code_challenge"))
			if query.Get("code_challenge_method") != "S256" || query.Get("scope") != xboxScope {
				t.Fatal("missing PKCE or Xbox scope")
			}
			req := &v1.CompleteMicrosoftLoginRequest{Code: "issued-code", State: query.Get("state")}
			for _, attempt := range []struct {
				state, origin string
				code          connect.Code
			}{
				{randomProof(), testOrigin, connect.CodeUnauthenticated},
				{req.State, "https://other.invalid", connect.CodePermissionDenied},
			} {
				bad := connect.NewRequest(&v1.CompleteMicrosoftLoginRequest{Code: req.Code, State: attempt.state})
				bad.Header().Set("Origin", attempt.origin)
				if _, err = client.CompleteMicrosoftLogin(ctx, bad); connect.CodeOf(err) != attempt.code {
					t.Fatalf("state/origin error: %v", err)
				}
			}
			otherBrowser := authClient(t, s)
			if _, err = otherBrowser.CompleteMicrosoftLogin(ctx, connect.NewRequest(req)); connect.CodeOf(err) != connect.CodeUnauthenticated {
				t.Fatalf("browser binding: %v", err)
			}
			response, err := client.CompleteMicrosoftLogin(ctx, connect.NewRequest(req))
			if tc.code != 0 {
				if connect.CodeOf(err) != tc.code {
					t.Fatalf("expected %s, got %v", tc.code, err)
				}
			} else {
				if err != nil || response.Msg.Session.GetPlayer().GetUuid() != playerUUID {
					t.Fatalf("completing sign in: %v, %v", response, err)
				}
				session, err := client.GetSession(ctx, connect.NewRequest(&v1.GetSessionRequest{}))
				if err != nil || session.Msg.GetSession().GetPlayer().GetName() != "PlayerName" {
					t.Fatalf("reading session: %v, %v", session, err)
				}
			}
			if _, err = client.CompleteMicrosoftLogin(ctx, connect.NewRequest(req)); connect.CodeOf(err) != connect.CodeUnauthenticated {
				t.Fatalf("replayed state: %v", err)
			}
			expected := []string{"/token", "/xbox", "/xsts", "/minecraft", "/profile"}
			for _, path := range expected {
				select {
				case observed := <-paths:
					if observed != path {
						t.Fatalf("expected %s, got %s", path, observed)
					}
				default:
					t.Fatalf("expected call to %s", path)
				}
				if path == tc.failingPath {
					break
				}
			}
			if len(paths) != 0 {
				t.Fatal("unexpected extra provider call")
			}
		})
	}
}

func TestLinkCodeAndSession(t *testing.T) {
	for _, tc := range []struct {
		name, role, subject string
		elapsed             time.Duration
		redeem              connect.Code
	}{
		{name: "lobby code is single use", role: "lobby", subject: "server:lobby-1"},
		{name: "proxy code expires", role: "proxy", subject: "proxy:edge", elapsed: linkTTL, redeem: connect.CodeUnauthenticated},
		{name: "agent is denied", role: "agent", subject: "agent:node"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, key := testService(t, "http://unused.invalid")
			s.config.ValidateLinkIssuer = func(_ context.Context, claims platform.Claims) bool {
				return claims.ServerUID == "lobby-incarnation"
			}
			s.config.PlayerOnLobby = func(claims platform.Claims, id string) bool {
				return claims.Subject == "server:lobby-1" && id == playerUUID
			}
			now := time.Now().Truncate(time.Second)
			fakeNow := atomic.Int64{}
			fakeNow.Store(now.Unix())
			s.now = func() time.Time { return time.Unix(fakeNow.Load(), 0) }
			client := authClient(t, s)
			req := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: playerUUID, Name: "PlayerName"}})
			claims := platform.Claims{Role: tc.role, Subject: tc.subject, ExpiresAt: now.Add(time.Hour).Unix()}
			if tc.role == "lobby" {
				claims.ServerUID = "lobby-incarnation"
			}
			token, err := platform.SignToken(key, claims)
			if err != nil {
				t.Fatal(err)
			}
			req.Header().Set("Authorization", "Bearer "+token)
			issued, err := client.CreateLinkCode(t.Context(), req)
			if tc.role == "agent" {
				if connect.CodeOf(err) != connect.CodePermissionDenied {
					t.Fatalf("agent must not issue link codes: %v", err)
				}
				return
			}
			if err != nil || len(issued.Msg.Code) != 6 {
				t.Fatalf("issued link code: %v, %v", issued, err)
			}
			fakeNow.Add(int64(tc.elapsed / time.Second))
			if tc.redeem != 0 {
				_, err = client.RedeemLinkCode(t.Context(), connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: issued.Msg.Code}))
				if connect.CodeOf(err) != tc.redeem {
					t.Fatalf("expired code error: %v", err)
				}
				return
			}
			var wg sync.WaitGroup
			var successes atomic.Int32
			for range 8 {
				wg.Go(func() {
					response, err := client.RedeemLinkCode(t.Context(), connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: strings.ToLower(issued.Msg.Code)}))
					if err == nil && response.Msg.GetSession().GetPlayer().GetUuid() == playerUUID {
						successes.Add(1)
					} else if connect.CodeOf(err) != connect.CodeUnauthenticated {
						t.Errorf("unexpected redemption result: %v", err)
					}
				})
			}
			wg.Wait()
			if successes.Load() != 1 {
				t.Fatalf("expected one redemption, got %d", successes.Load())
			}
			session, err := client.GetSession(t.Context(), connect.NewRequest(&v1.GetSessionRequest{}))
			if err != nil || session.Msg.GetSession() == nil {
				t.Fatalf("missing session: %v", err)
			}
			logout, err := client.Logout(t.Context(), connect.NewRequest(&v1.LogoutRequest{}))
			if err != nil || len(logout.Header().Values("Set-Cookie")) != 2 {
				t.Fatalf("logout: %v", err)
			}
			session, err = client.GetSession(t.Context(), connect.NewRequest(&v1.GetSessionRequest{}))
			if err != nil || session.Msg.GetSession() != nil {
				t.Fatalf("session survived logout: %v", err)
			}
		})
	}
}

func TestAnonymousClientIsolation(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	now := time.Now()
	s.now = func() time.Time { return now }
	s.proxies = &proxySet{static: []netip.Prefix{netip.MustParsePrefix("127.0.0.1/32")}}
	client := authClient(t, s)
	start := func(ip, agent string) error {
		req := connect.NewRequest(&v1.BeginMicrosoftLoginRequest{})
		req.Header().Set("X-Forwarded-For", ip)
		req.Header().Set("User-Agent", agent)
		_, err := client.BeginMicrosoftLogin(t.Context(), req)
		return err
	}
	redeem := func(ip, code string) error {
		req := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: code})
		req.Header().Set("X-Forwarded-For", ip)
		_, err := client.RedeemLinkCode(t.Context(), req)
		return err
	}
	for i := range 130 {
		err := start("192.0.2.1", strconv.Itoa(i))
		if (i < 12 && err != nil) || (i >= 12 && connect.CodeOf(err) != connect.CodeResourceExhausted) {
			t.Fatalf("start %d: %v", i, err)
		}
		err = redeem("192.0.2.1", "bad")
		if (i < 8 && connect.CodeOf(err) != connect.CodeInvalidArgument) || (i >= 8 && connect.CodeOf(err) != connect.CodeResourceExhausted) {
			t.Fatalf("redeem %d: %v", i, err)
		}
	}
	if err := start("192.0.2.2", "browser"); err != nil {
		t.Fatal(err)
	}
	if err := redeem("192.0.2.2", "AAAAAA"); connect.CodeOf(err) != connect.CodeUnauthenticated {
		t.Fatal(err)
	}
	now = now.Add(8 * time.Second)
	if err := start("192.0.2.1", "browser"); err != nil {
		t.Fatal(err)
	}
	header := http.Header{"X-Forwarded-For": []string{"192.0.2.2"}}
	if ip := s.clientIP("192.0.2.1:9999", header); ip.String() != "192.0.2.1" {
		t.Fatalf("untrusted forwarding accepted: %s", ip)
	}
}
