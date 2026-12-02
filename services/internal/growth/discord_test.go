package growth

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func TestDiscordIdentityAnnouncementAndOptIn(t *testing.T) {
	ctx := t.Context()
	var received []announcement
	var roles []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/users/@me":
			if r.Header.Get("Authorization") != "Bearer known-oauth-access-token" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_, _ = w.Write([]byte(`{"id":"1234567890"}`))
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
		guild: "24680", roles: map[string]string{"lantern": "24700"}}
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
	if _, err := s.UnlinkDiscord(rpc, connect.NewRequest(&v1.UnlinkDiscordRequest{})); err != nil {
		t.Fatal(err)
	}
	drain(t, s)
	expected := []string{"PUT /guilds/24680/members/1234567890/roles/24700", "DELETE /guilds/24680/members/1234567890/roles/24700"}
	if !reflect.DeepEqual(roles, expected) {
		t.Fatalf("role changes: %v", roles)
	}
}
