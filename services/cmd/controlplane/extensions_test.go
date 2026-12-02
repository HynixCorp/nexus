package main

import (
	"crypto/ed25519"
	"encoding/base64"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

func TestExtensionRoutesAndBrowserActor(t *testing.T) {
	const origin = "http://localhost:5173"
	const playerID = "fe117020-87cc-4772-92b7-497ded690ad3"
	t.Setenv("NEXUS_WEB_ORIGIN", origin)
	t.Setenv("NEXUS_MICROSOFT_CLIENT_ID", "")
	t.Setenv("NEXUS_MICROSOFT_CLIENT_SECRET", "")
	t.Setenv("NEXUS_STRIPE_ENABLED", "false")
	_, webKey, err := ed25519.GenerateKey(nil)
	require(t, err)
	path := filepath.Join(t.TempDir(), "web.key")
	require(t, os.WriteFile(path, []byte(base64.StdEncoding.EncodeToString(webKey.Seed())), 0600))
	t.Setenv("NEXUS_WEB_JWT_PRIVATE_KEY_FILE", path)
	public, private, err := ed25519.GenerateKey(nil)
	require(t, err)
	metadata, err := cp.NewService(cp.DefaultConfig(), cp.NewMemoryStore(), nil, nil, nil)
	require(t, err)
	ext, err := configureExtensions(t.Context(), nil, metadata, public, nil)
	require(t, err)
	server := httptest.NewServer(ext.handler(metadata, public, nil, nil))
	t.Cleanup(server.Close)
	client := server.Client()
	client.Jar, err = cookiejar.New(nil)
	require(t, err)

	auth := nexusv1connect.NewAuthServiceClient(client, server.URL)
	proxyToken, err := platform.SignToken(private, platform.Claims{Role: "proxy", Subject: "proxy:*"})
	require(t, err)
	issue := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: playerID, Name: "NexusPlayer"}})
	issue.Header().Set("Authorization", "Bearer "+proxyToken)
	codes, err := auth.CreateLinkCode(t.Context(), issue)
	require(t, err)
	redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: codes.Msg.Code})
	redeem.Header().Set("Origin", origin)
	_, err = auth.RedeemLinkCode(t.Context(), redeem)
	require(t, err)

	players := nexusv1connect.NewPlayerServiceClient(client, server.URL)
	profile := connect.NewRequest(&v1.GetProfileRequest{Uuid: "c39d5b64-13d5-4a81-a310-f49ac1fe68f9"})
	profile.Header().Set("Origin", origin)
	response, err := players.GetProfile(t.Context(), profile)
	require(t, err)
	if response.Msg.Profile.GetUuid() != playerID {
		t.Fatalf("browser UUID was allowed to override the signed actor: %v", response.Msg.Profile)
	}
	profile.Header().Set("Origin", "http://localhost:7777")
	if _, err := players.GetProfile(t.Context(), profile); connect.CodeOf(err) != connect.CodeUnauthenticated {
		t.Fatalf("cross-origin cookie authenticated: %v", err)
	}

	billing := nexusv1connect.NewBillingServiceClient(client, server.URL)
	result, err := billing.GetBillingStatus(t.Context(), connect.NewRequest(&v1.GetBillingStatusRequest{}))
	require(t, err)
	if result.Msg.Enabled {
		t.Fatal("disabled billing reported availability")
	}
	moderation := nexusv1connect.NewModerationServiceClient(client, server.URL)
	check := connect.NewRequest(&v1.GetActivePunishmentsRequest{PlayerUuid: playerID})
	check.Header().Set("Authorization", "Bearer "+proxyToken)
	_, err = moderation.GetActivePunishments(t.Context(), check)
	require(t, err)
	webhook, err := client.Post(server.URL+"/webhooks/stripe", "application/json", http.NoBody)
	require(t, err)
	defer webhook.Body.Close()
	if webhook.StatusCode != http.StatusNotFound {
		t.Fatalf("disabled Stripe webhook status %d", webhook.StatusCode)
	}
}

func require(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func TestHelperMuteLimit(t *testing.T) {
	for raw, want := range map[string]time.Duration{"": 24 * time.Hour, "6h": 6 * time.Hour, "90m": 90 * time.Minute} {
		got, err := helperMuteLimit(raw)
		if err != nil || got != want {
			t.Fatalf("helperMuteLimit(%q) = %v, %v; want %v", raw, got, err, want)
		}
	}
	for _, raw := range []string{"soon", "0s", "500ms", "-1h"} {
		if _, err := helperMuteLimit(raw); err == nil {
			t.Fatalf("helperMuteLimit(%q) accepted an invalid limit", raw)
		}
	}
}
