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
		record("other-mode", "boat", alice, 8500)
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			board := query("dropper", period)
			require.Len(t, board.Entries, 2)
			require.Equal(t, alice, board.Entries[0].Player.Uuid, "UUID breaks ties")
			require.Equal(t, bob, board.Entries[1].Player.Uuid)
			require.Equal(t, int64(2200), board.Entries[0].Value)
			overall := query("", period)
			require.Equal(t, int64(2200), overall.MyRank.Value)
			boat := query("boat", period)
			require.Len(t, boat.Entries, 1)
			require.Equal(t, int64(8500), boat.Entries[0].Value)
		}
		profile, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		game := profile.Msg.Profile.Games[0]
		require.Equal(t, int64(7), game.Lifetime["games_played"])
		require.Equal(t, int64(2200), game.Lifetime[stat])
		require.Equal(t, int64(2200), game.Season[stat])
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

func TestBestStatMinimumAndRemoval(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		const game, mode, stat = "races", "boat", "best_time_ms"
		s, _, now := testService(t, store, func(cfg *Config) {
			cfg.Achievements = []AchievementRule{{
				ID: "legacy-stat", Name: "Legacy stat", Goal: Goal{Game: game, Stat: stat}, Tiers: []int64{1},
			}}
		})
		require.NoError(t, store.write(t.Context(), func(tx transaction) error {
			return save(tx, "stats", alice, game+":"+mode, statGroup{Game: game, Mode: mode, Values: map[string]int64{stat: 85000}})
		}))
		record := func(id, winner, loser string, elapsed int64) {
			event := duel(*now, id, mode, winner, loser, map[string]int64{"games_played": 1, stat: elapsed})
			event.Result.GameType = game
			require.NoError(t, s.Ingest(t.Context(), event, true))
			require.NoError(t, s.Ingest(t.Context(), event, true))
		}
		query := func(mode string, period v1.ProgressionPeriod) *v1.GetProgressionLeaderboardResponse {
			result, err := s.GetProgressionLeaderboard(as(t, "lobby"), connect.NewRequest(&v1.GetProgressionLeaderboardRequest{
				GameType: game, StatKey: stat, Mode: mode, Period: period, ActorUuid: alice,
			}))
			require.NoError(t, err)
			return result.Msg
		}
		record("valid", alice, bob, 8000)
		record("other", bob, alice, 9000)
		record("below-floor", alice, bob, 7999)
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			require.Equal(t, int64(8000), query(mode, period).MyRank.GetValue())
			require.Equal(t, int64(8000), query("", period).MyRank.GetValue())
		}
		profile, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		require.Equal(t, int64(3), profile.Msg.Profile.Games[0].Lifetime["games_played"])
		require.Equal(t, int64(8000), profile.Msg.Profile.Games[0].Lifetime[stat])
		require.Equal(t, int64(8000), profile.Msg.Profile.Games[0].Season[stat])
		require.Empty(t, profile.Msg.Profile.Achievements)
		require.NoError(t, store.read(t.Context(), func(tx transaction) error {
			flags, err := loadAll[bestStatFlag](tx, "best-stat-flag", alice)
			require.NoError(t, err)
			require.Equal(t, []bestStatFlag{{
				ServerID: "arena-one", ResultID: "below-floor", Game: game, Mode: mode, Stat: stat,
				Value: 7999, Minimum: 8000, At: now.Truncate(time.Microsecond),
			}}, flags)
			return nil
		}))

		req := &v1.RemoveBestStatEntryRequest{
			PlayerUuid: alice, GameType: game, StatKey: stat, Mode: mode,
			Reason: "Invalid race confirmed", IdempotencyKey: "support-1",
		}
		_, err = s.RemoveBestStatEntry(as(t, "web"), connect.NewRequest(req))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		admin := as(t, "admin")
		req.StatKey = "games_played"
		_, err = s.RemoveBestStatEntry(admin, connect.NewRequest(req))
		require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(err))
		req.StatKey = stat
		reply, err := s.RemoveBestStatEntry(admin, connect.NewRequest(req))
		require.NoError(t, err)
		require.True(t, reply.Msg.Removed)
		modeBoard := query(mode, allTime)
		require.Nil(t, modeBoard.MyRank)
		require.Len(t, modeBoard.Entries, 1)
		require.Equal(t, bob, modeBoard.Entries[0].Player.Uuid)
		require.Equal(t, int64(8000), query("", allTime).MyRank.GetValue())
		require.Equal(t, int64(8000), query(mode, seasonal).MyRank.GetValue())
		require.NoError(t, store.read(t.Context(), func(tx transaction) error {
			audits, err := loadAll[audit](tx, "audit", alice)
			require.NoError(t, err)
			require.Len(t, audits, 1)
			require.Equal(t, "admin:tester", audits[0].Actor)
			require.Equal(t, req.Reason, audits[0].Reason)
			require.Equal(t, &bestStatRemoval{Board: board{
				Period: allTime, Metric: statMetric, Game: game, Key: bestScoreKey(stat, mode),
			}, Removed: true}, audits[0].BestStatRemoval)
			return nil
		}))

		record("future-valid", alice, bob, 8500)
		reply, err = s.RemoveBestStatEntry(admin, connect.NewRequest(req))
		require.NoError(t, err)
		require.True(t, reply.Msg.Removed)
		require.Equal(t, int64(8500), query(mode, allTime).MyRank.GetValue())
		req.Mode = ""
		_, err = s.RemoveBestStatEntry(admin, connect.NewRequest(req))
		require.Equal(t, connect.CodeAlreadyExists, connect.CodeOf(err))
	})
}

func TestBestStatsConfigValidation(t *testing.T) {
	cfg, err := LoadConfig(`{"bestStats":{"sprint":["penalties"]},"bestStatMinimums":[
		{"game":"sprint","stat":"penalties","mode":"long","minimum":5},
		{"game":"sprint","stat":"penalties","minimum":2}
	]}`)
	require.NoError(t, err)
	require.True(t, cfg.IsBestStat("sprint", "penalties"))
	require.True(t, cfg.IsBestStat("races", "best_time_ms"))
	require.Equal(t, int64(5), cfg.bestStatMinimum("sprint", "penalties", "long"))
	require.Equal(t, int64(2), cfg.bestStatMinimum("sprint", "penalties", "short"))
	require.Equal(t, int64(1), cfg.bestStatMinimum("races", "best_time_ms", "boat"))

	cfg, err = LoadConfig(`{"bestStats":{"races":[]}}`)
	require.NoError(t, err)
	require.Empty(t, cfg.BestStatMinimums)

	for _, bad := range []string{
		`{"bestStats":{"bad:game":["elapsed"]}}`,
		`{"bestStats":{"sprint":["elapsed","elapsed"]}}`,
		`{"bestStats":{"sprint":["best_winstreak"]}}`,
		`{"bestStats":{"parkour":["best_time_ms"]}}`,
		`{"bestStatMinimums":[{"game":"races","stat":"wins","minimum":10}]}`,
		`{"bestStatMinimums":[{"game":"races","stat":"best_time_ms","minimum":0}]}`,
		`{"bestStatMinimums":[{"game":"races","stat":"best_time_ms","mode":"bad:mode","minimum":10}]}`,
		`{"bestStatMinimums":[{"game":"races","stat":"best_time_ms","minimum":10},{"game":"races","stat":"best_time_ms","minimum":20}]}`,
	} {
		_, err := LoadConfig(bad)
		require.Error(t, err, bad)
	}
}
