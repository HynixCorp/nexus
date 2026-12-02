package progression

import (
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

func TestAnonymousBattlePassPreview(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, economy, now := testService(t, store, nil)
		*now = now.Truncate(time.Minute).Add(time.Second)
		ctx := t.Context()
		var seasonID string
		require.NoError(t, store.write(ctx, func(tx transaction) error {
			season, err := requireSeason(tx, "", *now)
			if err != nil {
				return err
			}
			seasonID = season.ID
			if err := save(tx, "pass-xp", alice, season.ID, int64(12345)); err != nil {
				return err
			}
			return save(tx, "receipt", alice, passKey(season.ID, 1, freeTrack), receipt{})
		}))
		economy.premium[alice+":"+seasonID] = true
		key, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		lobby, err := platform.SignToken(private, platform.Claims{Role: "lobby", Subject: "server:test"})
		require.NoError(t, err)
		_, handler := s.Handler(key, nil, false, nil)
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)

		progressRequest := connect.NewRequest(&v1.GetBattlePassRequest{ActorUuid: alice})
		progressRequest.Header().Set("Authorization", "Bearer "+lobby)
		mine, err := client.GetBattlePass(ctx, progressRequest)
		require.NoError(t, err)
		require.EqualValues(t, 12345, mine.Msg.Progress.Xp)
		require.True(t, mine.Msg.Progress.PremiumUnlocked)
		require.True(t, mine.Msg.Progress.Tiers[0].FreeClaimed)

		for _, test := range []struct {
			name          string
			season, actor string
			code          connect.Code
		}{
			{"active season", "", "", 0},
			{"actor cannot request private progress", seasonID, alice, 0},
			{"missing season", "missing-season", "", connect.CodeNotFound},
			{"invalid season", "...", "", connect.CodeInvalidArgument},
		} {
			t.Run(test.name, func(t *testing.T) {
				res, err := client.GetBattlePass(ctx, connect.NewRequest(&v1.GetBattlePassRequest{SeasonId: test.season, ActorUuid: test.actor}))
				if test.code != 0 {
					require.Equal(t, test.code, connect.CodeOf(err), err)
					return
				}
				require.NoError(t, err)
				p := res.Msg.Progress
				require.True(t, proto.Equal(mine.Msg.Progress.Season, p.Season))
				require.Zero(t, p.Xp)
				require.False(t, p.PremiumUnlocked)
				require.Len(t, p.Tiers, len(mine.Msg.Progress.Tiers))
				for i, tier := range p.Tiers {
					shown := proto.CloneOf(mine.Msg.Progress.Tiers[i])
					shown.FreeClaimed, shown.PremiumClaimed = false, false
					require.True(t, proto.Equal(shown, tier))
				}
			})
		}
		_, err = client.ClaimBattlePassReward(ctx, connect.NewRequest(&v1.ClaimBattlePassRewardRequest{
			ActorUuid: alice, SeasonId: seasonID, Tier: 1, Track: freeTrack,
		}))
		require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), err)
		for i := 4; i < 60; i++ {
			_, err = client.GetBattlePass(ctx, connect.NewRequest(&v1.GetBattlePassRequest{}))
			require.NoError(t, err)
		}
		_, err = client.GetBattlePass(ctx, connect.NewRequest(&v1.GetBattlePassRequest{}))
		require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(err), err)
		*now = now.Add(time.Minute)
		_, err = client.GetBattlePass(ctx, connect.NewRequest(&v1.GetBattlePassRequest{}))
		require.NoError(t, err)
	})
}
