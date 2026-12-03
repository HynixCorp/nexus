package growth

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/stretchr/testify/require"
)

func TestDiscordIdentityAnnouncementAndOptIn(t *testing.T) {
	ctx := t.Context()
	var received []announcement
	var roles []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/oauth2/@me":
			if r.Header.Get("Authorization") != "Bearer known-oauth-access-token" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_, _ = w.Write([]byte(`{"application":{"id":"46801"},"user":{"id":"1234567890"},"scopes":["identify"]}`))
		case r.URL.Path == "/webhook":
			var webhook struct {
				Embeds  []announcement
				Allowed struct{ Parse []string } `json:"allowed_mentions"`
			}
			if err := json.NewDecoder(r.Body).Decode(&webhook); err != nil || webhook.Allowed.Parse == nil || len(webhook.Allowed.Parse) != 0 ||
				len(webhook.Embeds) != 1 || r.Header.Get("Content-Type") != "application/json" {
				t.Errorf("webhook: %+v, %v", webhook, err)
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			received = append(received, webhook.Embeds[0])
			w.WriteHeader(http.StatusNoContent)
		case strings.HasPrefix(r.URL.Path, "/guilds/"):
			if r.Header.Get("Authorization") != "Bot known-bot-token" {
				t.Error("expected bot authorization")
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			roles = append(roles, r.Method+" "+r.URL.Path)
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer server.Close()
	now := time.Now()
	cfg := DefaultConfig()
	cfg.DiscordEnabled = true
	cfg.DiscordClientID = "46801"
	s := testService(t, NewMemoryStore(), cfg, Dependencies{
		RedeemLink: func(_ context.Context, code, _ string, _ http.Header) (string, error) {
			if code != "ABCDE2" {
				t.Errorf("unexpected code %s", code)
			}
			return firstPlayer, nil
		},
		SupporterRank: func(context.Context, string) (string, error) { return "lantern", nil },
		Profile: func(context.Context, string) (*v1.PlayerProfile, error) {
			return &v1.PlayerProfile{Name: "SamplePlayer"}, nil
		},
	}, &now)
	s.discord = discordClient{http: server.Client(), api: server.URL, webhook: server.URL + "/webhook", token: "known-bot-token",
		guild: "24680", clientID: cfg.DiscordClientID, roles: map[string]string{"lantern": "24700"}}
	req := connect.NewRequest(&v1.LinkDiscordRequest{LinkCode: "abcde2", DiscordAccessToken: "known-oauth-access-token"})
	link, err := s.LinkDiscord(ctx, req)
	if err != nil || link.Msg.Status.DiscordUserId != "1234567890" || link.Msg.Status.PurchaseShoutouts {
		t.Fatalf("link: %v, %v", link, err)
	}
	if _, err := s.linkDiscord(ctx, secondPlayer, "1234567890"); err != errConflict {
		t.Fatalf("shared Discord identity: %v", err)
	}
	if err := s.observeEconomy(ctx, event{ID: "purchase:first", Kind: "purchase", Player: firstPlayer,
		Product: "product-one", Currency: "usd", Gross: 1000, At: now}); err != nil {
		t.Fatal(err)
	}
	drain(t, s)
	if len(received) != 0 {
		t.Fatal("purchase shoutouts must be off by default")
	}
	rpc := context.WithValue(ctx, actorKey{}, firstPlayer)
	if _, err := s.SetPurchaseShoutouts(rpc, connect.NewRequest(&v1.SetPurchaseShoutoutsRequest{Enabled: true})); err != nil {
		t.Fatal(err)
	}
	fact := event{ID: "purchase:second", Kind: "purchase", Player: firstPlayer, Product: "product-two", Currency: "usd", Gross: 900, At: now}
	for range 2 {
		if err := s.observeEconomy(ctx, fact); err != nil {
			t.Fatal(err)
		}
	}
	announce := &v1.PublishGrowthAnnouncementRequest{Kind: v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_HIGHLIGHT,
		Title: "Final match", Description: "A close final. @everyone", IdempotencyKey: "match-final"}
	for range 2 {
		if _, err := s.PublishGrowthAnnouncement(ctx, connect.NewRequest(announce)); err != nil {
			t.Fatal(err)
		}
	}
	drain(t, s)
	if len(received) != 2 || received[0].Title != "Highlight · Final match" || !strings.Contains(received[1].Description, "SamplePlayer") {
		t.Fatalf("deliveries: %v", received)
	}
	// A renewed opt-in covers only purchases from the new consent period.
	fact.ID = "purchase:before-opt-out"
	require.NoError(t, s.observeEconomy(ctx, fact))
	now = now.Add(time.Minute)
	_, err = s.SetPurchaseShoutouts(rpc, connect.NewRequest(&v1.SetPurchaseShoutoutsRequest{}))
	require.NoError(t, err)
	now = now.Add(time.Minute)
	_, err = s.SetPurchaseShoutouts(rpc, connect.NewRequest(&v1.SetPurchaseShoutoutsRequest{Enabled: true}))
	require.NoError(t, err)
	drain(t, s)
	require.Len(t, received, 2)
	if _, err := s.UnlinkDiscord(rpc, connect.NewRequest(&v1.UnlinkDiscordRequest{})); err != nil {
		t.Fatal(err)
	}
	drain(t, s)
	expected := []string{"PUT /guilds/24680/members/1234567890/roles/24700", "DELETE /guilds/24680/members/1234567890/roles/24700"}
	if !reflect.DeepEqual(roles, expected) {
		t.Fatalf("role changes: %v", roles)
	}
}

func TestDiscordLinkRateAndAudience(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		cfg := DefaultConfig()
		cfg.DiscordEnabled, cfg.DiscordClientID = true, "46801"
		var lookedUp, redeemed atomic.Int32
		discord := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			lookedUp.Add(1)
			if r.URL.Path != "/oauth2/@me" {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			app, id, scopes := cfg.DiscordClientID, "123456", `["identify"]`
			switch r.Header.Get("Authorization") {
			case "Bearer wrong-app-oauth-token":
				app = "56802"
			case "Bearer no-identify-oauth-token":
				scopes = `[]`
			case "Bearer different-oauth-token":
				id = "123457"
			}
			fmt.Fprintf(w, `{"application":{"id":%q},"user":{"id":%q},"scopes":%s}`, app, id, scopes)
		}))
		t.Cleanup(discord.Close)
		now := time.Now().Truncate(time.Minute)
		s := testService(t, db, cfg, Dependencies{RedeemLink: func(context.Context, string, string, http.Header) (string, error) {
			redeemed.Add(1)
			return "", connect.NewError(connect.CodeInvalidArgument, errInvalid)
		}}, &now)
		s.discord.api = discord.URL
		pub, key, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		auth, err := webauth.New(webauth.Config{SigningKey: key, ServiceKey: pub, Origin: "http://localhost",
			Store: webauth.NewMemoryStore(), TrustedProxyCIDRs: "127.0.0.1"})
		require.NoError(t, err)
		_, handler := s.Handler(pub)
		server := httptest.NewServer(auth.Middleware(handler))
		t.Cleanup(server.Close)
		client := nexusv1connect.NewGrowthServiceClient(server.Client(), server.URL)
		link := func(ip, token string) connect.Code {
			req := connect.NewRequest(&v1.LinkDiscordRequest{LinkCode: "ABCDE2", DiscordAccessToken: token})
			req.Header().Set("X-Forwarded-For", ip)
			_, err := client.LinkDiscord(t.Context(), req)
			return connect.CodeOf(err)
		}
		for _, tc := range []struct{ ip, token string }{
			{"192.0.2.2", "wrong-app-oauth-token"},
			{"192.0.2.3", "no-identify-oauth-token"},
		} {
			require.Equal(t, connect.CodeUnauthenticated, link(tc.ip, tc.token))
		}
		for range 12 {
			require.Equal(t, connect.CodeUnauthenticated, link("192.0.2.4", "wrong-app-oauth-token"))
		}
		require.Equal(t, connect.CodeResourceExhausted, link("192.0.2.4", "wrong-app-oauth-token"))
		require.EqualValues(t, 14, lookedUp.Load())
		require.Zero(t, redeemed.Load())
		for i := 10; i < 16; i++ {
			require.Equal(t, connect.CodeInvalidArgument, link(fmt.Sprintf("192.0.2.%d", i), "right-app-oauth-token"))
		}
		require.Equal(t, connect.CodeResourceExhausted, link("192.0.2.19", "right-app-oauth-token"))
		require.Equal(t, connect.CodeInvalidArgument, link("192.0.2.19", "different-oauth-token"))
		require.EqualValues(t, 7, redeemed.Load())
		now = now.Add(time.Minute)
		require.Equal(t, connect.CodeInvalidArgument, link("192.0.2.4", "right-app-oauth-token"))
	})
}
