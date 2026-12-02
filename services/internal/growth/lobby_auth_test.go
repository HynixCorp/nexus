package growth

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
)

func TestIssuedLobbyCannotClaimDailyForRemotePlayer(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		now := time.Now()
		s := testService(t, db, DefaultConfig(), Dependencies{
			Granter:       grants{},
			ValidateLobby: func(context.Context, platform.Claims) bool { return true },
			PlayerOnLobby: func(_ platform.Claims, player string) bool { return player == firstPlayer },
		}, &now)
		key, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		token, err := platform.SignToken(private, platform.Claims{Subject: "server:lobby-one", Role: "lobby",
			ServerUID: "lobby-uid", IssuedAt: now.Unix(), ExpiresAt: now.Add(time.Hour).Unix()})
		require.NoError(t, err)
		_, handler := s.Handler(key)
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		client := nexusv1connect.NewGrowthServiceClient(server.Client(), server.URL)
		for _, tc := range []struct {
			player string
			want   connect.Code
		}{{firstPlayer, 0}, {secondPlayer, connect.CodePermissionDenied}} {
			req := connect.NewRequest(&v1.ClaimDailyRewardRequest{PlayerUuid: tc.player, Day: now.UTC().Format(time.DateOnly)})
			req.Header().Set("Authorization", "Bearer "+token)
			_, err := client.ClaimDailyReward(t.Context(), req)
			if tc.want == 0 {
				require.NoError(t, err)
			} else {
				require.Equal(t, tc.want, connect.CodeOf(err), err)
			}
		}
	})
}
