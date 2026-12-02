package progression

import (
	"crypto/ed25519"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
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
		proxy, err := platform.SignToken(private, platform.Claims{Role: "proxy", Subject: "proxy:test"})
		require.NoError(t, err)
		_, handler := s.Handler(key, nil, false, nil)
		_, webKey, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		const origin = "http://localhost"
		auth, err := webauth.New(webauth.Config{SigningKey: webKey, ServiceKey: key, Origin: origin, Store: webauth.NewMemoryStore()})
		require.NoError(t, err)
		issue := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: alice, Name: "Alice"}})
		issue.Header().Set("Authorization", "Bearer "+proxy)
		code, err := auth.CreateLinkCode(ctx, issue)
		require.NoError(t, err)
		redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: code.Msg.Code})
		redeem.Header().Set("Origin", origin)
		session, err := auth.RedeemLinkCode(ctx, redeem)
		require.NoError(t, err)
		cookies := (&http.Response{Header: session.Header()}).Cookies()
		require.NotEmpty(t, cookies)
		server := httptest.NewServer(auth.Middleware(handler))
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
		for i := 1; i <= 19; i++ {
			for range 60 {
				require.NoError(t, s.passPreviewReads.AllowClient(fmt.Sprintf("192.0.2.%d", i), *now))
			}
		}
		require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(s.passPreviewReads.AllowClient("192.0.2.100", *now)))
		signedIn := connect.NewRequest(&v1.GetBattlePassRequest{})
		signedIn.Header().Set("Origin", origin)
		signedIn.Header().Set("Cookie", cookies[0].Name+"="+cookies[0].Value)
		personal, err := client.GetBattlePass(ctx, signedIn)
		require.NoError(t, err)
		require.EqualValues(t, 12345, personal.Msg.Progress.Xp)
		require.True(t, personal.Msg.Progress.PremiumUnlocked)
		*now = now.Add(time.Minute)
		_, err = client.GetBattlePass(ctx, connect.NewRequest(&v1.GetBattlePassRequest{}))
		require.NoError(t, err)
	})
}

func TestAnonymousProgressionReadLimits(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		pub, key, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		auth, err := webauth.New(webauth.Config{SigningKey: key, ServiceKey: pub, Origin: "http://localhost",
			Store: webauth.NewMemoryStore(), TrustedProxyCIDRs: "127.0.0.1"})
		require.NoError(t, err)
		require.NoError(t, store.write(t.Context(), func(tx transaction) error {
			return save(tx, "player", alice, "", player{Name: "Alice"})
		}))
		_, handler := s.Handler(nil, nil, false, nil)
		server := httptest.NewServer(auth.Middleware(handler))
		t.Cleanup(server.Close)
		client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
		for _, test := range []struct {
			name string
			read func(int, string) error
		}{
			{"profile", func(_ int, ip string) error {
				req := connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice})
				req.Header().Set("X-Forwarded-For", ip)
				_, err := client.GetProgressionProfile(t.Context(), req)
				return err
			}},
			{"leaderboard", func(i int, ip string) error {
				req := connect.NewRequest(&v1.GetProgressionLeaderboardRequest{
					GameType: fmt.Sprintf("random-%d", i), StatKey: fmt.Sprintf("stat_%d", i), ActorUuid: alice,
				})
				req.Header().Set("X-Forwarded-For", ip)
				out, err := client.GetProgressionLeaderboard(t.Context(), req)
				if err == nil {
					require.Empty(t, out.Msg.Entries)
					require.Nil(t, out.Msg.MyRank)
				}
				return err
			}},
		} {
			t.Run(test.name, func(t *testing.T) {
				for i := range 60 {
					require.NoError(t, test.read(i, "192.0.2.4"))
				}
				require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(test.read(61, "192.0.2.4")))
				require.NoError(t, test.read(62, "192.0.2.5"))
				*now = now.Add(time.Minute)
				require.NoError(t, test.read(63, "192.0.2.4"))
			})
		}
		require.Empty(t, s.cache.entries)
	})
}
