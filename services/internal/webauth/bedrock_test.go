package webauth

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

func TestBedrockDashboardLink(t *testing.T) {
	s, key := testService(t, "http://unused.invalid")
	client := authClient(t, s)
	ref := &v1.PlayerRef{Uuid: "00000000-0000-0000-0009-01f328ef7a12", Name: ".Xbox_Player"}
	request := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: ref})
	token, err := platform.SignToken(key, platform.Claims{
		Role: "proxy", Subject: "proxy:bedrock", ExpiresAt: time.Now().Add(time.Hour).Unix(),
	})
	if err != nil {
		t.Fatal(err)
	}
	request.Header().Set("Authorization", "Bearer "+token)
	issued, err := client.CreateLinkCode(t.Context(), request)
	if err != nil {
		t.Fatal(err)
	}
	_, err = client.RedeemLinkCode(t.Context(), connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: issued.Msg.Code}))
	if err != nil {
		t.Fatal(err)
	}
	session, err := client.GetSession(t.Context(), connect.NewRequest(&v1.GetSessionRequest{}))
	if err != nil {
		t.Fatal(err)
	}
	player := session.Msg.GetSession().GetPlayer()
	if player.GetUuid() != ref.Uuid || player.GetName() != ref.Name {
		t.Fatalf("session player = %v, want %v", player, ref)
	}
	if _, err := normalizePlayer(ref.Uuid, ref.Name); err == nil {
		t.Fatal("Microsoft Java profile accepted a Floodgate-prefixed name")
	}
}
