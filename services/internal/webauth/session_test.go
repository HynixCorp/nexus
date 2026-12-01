package webauth

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
)

type browserPolicyFake struct {
	nexusv1connect.UnimplementedServerServiceHandler
}

func (browserPolicyFake) ListServers(_ context.Context, req *connect.Request[v1.ListServersRequest]) (*connect.Response[v1.ListServersResponse], error) {
	return connect.NewResponse(&v1.ListServersResponse{Servers: []*v1.Server{{
		Id: "srv-test", OwnerUuid: req.Msg.OwnerUuid, DisplayName: "Test", Description: "Directory",
		Address: &v1.Address{Host: "internal.pod"}, MemberUuids: []string{"private-member"},
		Settings: map[string]string{"seed": "private"},
	}}}), nil
}

func TestBrowserPolicy(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	s.config.Origin, s.secure = "https://nexus.test", true
	var now atomic.Int64
	now.Store(time.Now().Unix())
	s.now = func() time.Time { return time.Unix(now.Load(), 0) }
	header := make(http.Header)
	if _, err := s.setSession(header, &v1.PlayerRef{Uuid: playerUUID, Name: "PlayerName"}); err != nil {
		t.Fatal(err)
	}
	cookies := (&http.Response{Header: header}).Cookies()
	if len(cookies) != 1 || !cookies[0].Secure || !cookies[0].HttpOnly ||
		cookies[0].Name != "__Host-nexus_session" || cookies[0].Path != "/" || cookies[0].SameSite != http.SameSiteLaxMode {
		t.Fatalf("unsafe session cookie: %v", cookies)
	}
	cookie := cookies[0]
	payload, err := base64.RawURLEncoding.DecodeString(strings.Split(cookie.Value, ".")[1])
	if err != nil {
		t.Fatal(err)
	}
	var claims sessionClaims
	if err := json.Unmarshal(payload, &claims); err != nil || claims.Subject != "player:"+playerUUID || claims.Role != "player" {
		t.Fatalf("unexpected JWT claims: %+v, %v", claims, err)
	}
	handler := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			_, handled, err := BrowserClaims(ctx, req)
			if !handled || err != nil {
				return nil, err
			}
			response, err := next(ctx, req)
			if err == nil {
				FilterBrowserResponse(req, response)
			}
			return response, err
		}
	}))
	mux := http.NewServeMux()
	mux.Handle(nexusv1connect.NewServerServiceHandler(browserPolicyFake{}, handler))
	server := httptest.NewServer(s.Middleware(mux))
	defer server.Close()
	client := nexusv1connect.NewServerServiceClient(server.Client(), server.URL)
	for _, tc := range []struct {
		name, origin, token, owner string
		expires                    bool
		public                     bool
		code                       connect.Code
	}{
		{name: "public lookup removes private fields", public: true},
		{name: "owned UUID is replaced", origin: s.config.Origin, token: cookie.Value, owner: "spoofed-player"},
		{name: "private lookup requires identity", owner: playerUUID, code: connect.CodeUnauthenticated},
		{name: "cross-origin cookie denied", origin: "https://evil.test", token: cookie.Value, owner: playerUUID, code: connect.CodeUnauthenticated},
		{name: "tampered cookie denied", origin: s.config.Origin, token: cookie.Value + "x", owner: playerUUID, code: connect.CodeUnauthenticated},
		{name: "expired cookie denied", origin: s.config.Origin, token: cookie.Value, owner: playerUUID, expires: true, code: connect.CodeUnauthenticated},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if tc.expires {
				now.Add(int64(sessionTTL / time.Second))
			}
			req := connect.NewRequest(&v1.ListServersRequest{OwnerUuid: tc.owner, ViewerUuid: "spoofed-player"})
			req.Header().Set("Origin", tc.origin)
			if tc.token != "" {
				req.Header().Set("Cookie", cookie.Name+"="+tc.token)
			}
			result, err := client.ListServers(t.Context(), req)
			if tc.code != 0 {
				if connect.CodeOf(err) != tc.code {
					t.Fatalf("unexpected policy result: %v", err)
				}
				return
			}
			if err != nil || len(result.Msg.Servers) != 1 {
				t.Fatalf("unexpected response %v, %v", result, err)
			}
			row := result.Msg.Servers[0]
			if row.Address != nil {
				t.Fatal("browser response leaks pod address")
			}
			if tc.public {
				if len(row.MemberUuids) != 0 || row.OwnerUuid != "" || len(row.Settings) != 0 || row.DisplayName != "Test" {
					t.Fatalf("unexpected public projection: %v", row)
				}
			} else if row.OwnerUuid != playerUUID || len(row.MemberUuids) != 1 {
				t.Fatalf("unexpected owner projection: %v", row)
			}
		})
	}
}
