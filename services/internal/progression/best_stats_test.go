package progression

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
)

func TestConfiguredBestMatchStat(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		*now = now.Truncate(24 * time.Hour).Add(12 * time.Hour)
		const stat = "best_time_ms"
		record := func(id, mode, winner string, time int64) {
			loser := alice
			if winner == alice {
				loser = bob
			}
			event := duel(*now, id, mode, winner, loser, map[string]int64{"games_played": 1, stat: time})
			event.Result.GameType = "races"
			require.NoError(t, s.Ingest(t.Context(), event, true))
			require.NoError(t, s.Ingest(t.Context(), event, true))
		}
		query := func(mode string, period v1.ProgressionPeriod) *v1.GetProgressionLeaderboardResponse {
			out, err := s.GetProgressionLeaderboard(as(t, "lobby"), connect.NewRequest(&v1.GetProgressionLeaderboardRequest{
				GameType: "races", StatKey: stat, Mode: mode, ActorUuid: alice, Period: period,
			}))
			require.NoError(t, err)
			return out.Msg
		}

		record("one", "dropper", alice, 3500)
		require.Equal(t, int64(3500), query("dropper", daily).Entries[0].Value)
		record("two", "dropper", bob, 2200)
		record("three", "dropper", alice, 4000)
		record("four", "dropper", alice, 2200)
		record("invalid-one", "dropper", alice, 0)
		record("invalid-two", "boat", bob, -200)
		record("other-mode", "boat", alice, 1500)
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			board := query("dropper", period)
			require.Len(t, board.Entries, 2)
			require.Equal(t, alice, board.Entries[0].Player.Uuid, "UUID breaks ties")
			require.Equal(t, bob, board.Entries[1].Player.Uuid)
			require.Equal(t, int64(2200), board.Entries[0].Value)
			overall := query("", period)
			require.Equal(t, int64(1500), overall.MyRank.Value)
			boat := query("boat", period)
			require.Len(t, boat.Entries, 1)
			require.Equal(t, int64(1500), boat.Entries[0].Value)
		}
		profile, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		game := profile.Msg.Profile.Games[0]
		require.Equal(t, int64(7), game.Lifetime["games_played"])
		require.Equal(t, int64(1500), game.Lifetime[stat])
		require.Equal(t, int64(1500), game.Season[stat])
		for key := range game.Lifetime {
			require.NotContains(t, key, ":")
		}

		*now = now.Add(24 * time.Hour)
		record("next-day", "dropper", alice, 2700)
		require.Equal(t, int64(2700), query("dropper", daily).MyRank.Value)
		require.Equal(t, int64(2200), query("dropper", allTime).MyRank.Value)

		_, err = s.SetProgressionPrivacy(as(t, "lobby"), connect.NewRequest(&v1.SetProgressionPrivacyRequest{
			ActorUuid: alice, Private: true,
		}))
		require.NoError(t, err)
		hidden := query("dropper", allTime)
		require.Len(t, hidden.Entries, 1)
		require.Equal(t, bob, hidden.Entries[0].Player.Uuid)
		require.Equal(t, int64(2200), hidden.MyRank.Value)

		_, err = s.ResetProgression(as(t, "admin"), connect.NewRequest(&v1.ResetProgressionRequest{
			PlayerUuid: alice, Reason: "race test", IdempotencyKey: "race-best-reset",
		}))
		require.NoError(t, err)
		require.Nil(t, query("dropper", allTime).MyRank)
		require.Empty(t, query("boat", allTime).Entries)
	})
}

func TestBestStatsConfigValidation(t *testing.T) {
	cfg, err := LoadConfig(`{"bestStats":{"sprint":["penalties"]}}`)
	require.NoError(t, err)
	require.True(t, cfg.bestStat("sprint", "penalties"))
	require.True(t, cfg.bestStat("races", "best_time_ms"))

	for _, bad := range []string{
		`{"bestStats":{"bad:game":["elapsed"]}}`,
		`{"bestStats":{"sprint":["elapsed","elapsed"]}}`,
		`{"bestStats":{"sprint":["best_winstreak"]}}`,
		`{"bestStats":{"parkour":["best_time_ms"]}}`,
	} {
		_, err := LoadConfig(bad)
		require.Error(t, err, bad)
	}
}
