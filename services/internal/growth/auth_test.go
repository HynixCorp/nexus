package growth

import (
	"context"
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
)

func TestGrowthBrowserAndOperatorAuthorization(t *testing.T) {
	ctx := t.Context()
	pub, key, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	_, browserKey, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	var ownerRole atomic.Bool
	s := testService(t, NewMemoryStore(), DefaultConfig(), Dependencies{Granter: grants{}, Profile: func(context.Context, string) (*v1.PlayerProfile, error) {
		profile := new(v1.PlayerProfile)
		if ownerRole.Load() {
			profile.Roles = []string{"owner"}
		}
		return profile, nil
	}}, &now)
	const origin = "http://localhost"
	auth, err := webauth.New(webauth.Config{SigningKey: browserKey, ServiceKey: pub, Origin: origin, Store: webauth.NewMemoryStore()})
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	mux.Handle(auth.Handler())
	mux.Handle(s.Handler(pub))
	server := httptest.NewServer(auth.Middleware(mux))
	defer server.Close()
	authClient := nexusv1connect.NewAuthServiceClient(server.Client(), server.URL)
	growthClient := nexusv1connect.NewGrowthServiceClient(server.Client(), server.URL)
	credential := func(role string) string {
		t.Helper()
		subject := role + ":growth-test"
		if role == "lobby" {
			subject = "server:growth-test"
		}
		token, err := platform.SignToken(key, platform.Claims{Subject: subject, Role: role,
			IssuedAt: now.Unix(), ExpiresAt: now.Add(time.Minute).Unix()})
		if err != nil {
			t.Fatal(err)
		}
		return "Bearer " + token
	}
	issue := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: firstPlayer, Name: "Tester"}})
	issue.Header().Set("Authorization", credential("lobby"))
	issued, err := authClient.CreateLinkCode(ctx, issue)
	if err != nil {
		t.Fatal(err)
	}
	redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: issued.Msg.Code})
	redeem.Header().Set("Origin", origin)
	redeemed, err := authClient.RedeemLinkCode(ctx, redeem)
	if err != nil {
		t.Fatal(err)
	}
	cookies := (&http.Response{Header: redeemed.Header()}).Cookies()
	if len(cookies) == 0 {
		t.Fatal("session response did not set a cookie")
	}
	browser := func(h http.Header) {
		h.Set("Origin", origin)
		h.Set("Cookie", cookies[0].Name+"="+cookies[0].Value)
	}
	claim := connect.NewRequest(&v1.ClaimDailyRewardRequest{PlayerUuid: secondPlayer, Day: date(now)})
	browser(claim.Header())
	if _, err := growthClient.ClaimDailyReward(ctx, claim); err != nil {
		t.Fatal(err)
	}
	for _, player := range []string{firstPlayer, secondPlayer} {
		r, err := s.daily(ctx, player, "", false)
		if err != nil || r.GetClaimed() != (player == firstPlayer) {
			t.Fatalf("session actor mismatch: %v, %v", r, err)
		}
	}
	analytics := &v1.GetGrowthAnalyticsRequest{FromDay: date(now), UntilDay: date(now.AddDate(0, 0, 1))}
	lobby := connect.NewRequest(analytics)
	lobby.Header().Set("Authorization", credential("lobby"))
	if _, err := growthClient.GetGrowthAnalytics(ctx, lobby); connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("lobby analytics: %v", err)
	}
	member := connect.NewRequest(analytics)
	browser(member.Header())
	if _, err := growthClient.GetGrowthAnalytics(ctx, member); connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("member analytics: %v", err)
	}
	ownerRole.Store(true)
	owner := connect.NewRequest(analytics)
	browser(owner.Header())
	if _, err := growthClient.GetGrowthAnalytics(ctx, owner); err != nil {
		t.Fatal(err)
	}
	operator := connect.NewRequest(analytics)
	operator.Header().Set("Authorization", credential("admin"))
	if _, err := growthClient.GetGrowthAnalytics(ctx, operator); err != nil {
		t.Fatal(err)
	}
}
