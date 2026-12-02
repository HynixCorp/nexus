package progression

import (
	"slices"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestWinstreaksRepairLateResults(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		start := now.UTC().Truncate(24 * time.Hour).Add(time.Hour)
		*now = start.Add(2 * time.Hour)
		win := func(minute int, mode, key string) *v1.MatchResultEvent {
			return duel(start.Add(time.Duration(minute)*time.Minute), key, mode, alice, bob,
				map[string]int64{currentStreak: 999, bestStreak: 999})
		}
		loss := duel(start.Add(5*time.Minute), "loss-5", "casual", bob, alice, nil)
		profile := func() *v1.ProgressionGameStats {
			res, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
			require.NoError(t, err)
			require.Len(t, res.Msg.Profile.Games, 1)
			return res.Msg.Profile.Games[0]
		}
		check := func(got map[string]int64, current, best int64) {
			require.Equal(t, current, got[currentStreak])
			require.Equal(t, best, got[bestStreak])
		}
		boardValue := func(period v1.ProgressionPeriod, mode, key string, want int64) {
			req := &v1.GetProgressionLeaderboardRequest{Period: period, Metric: statMetric, GameType: "duels", Mode: mode,
				StatKey: key, ActorUuid: alice}
			res, err := s.GetProgressionLeaderboard(as(t, "lobby"), connect.NewRequest(req))
			require.NoError(t, err)
			require.NotNil(t, res.Msg.MyRank)
			require.Equal(t, want, res.Msg.MyRank.Value)
			for _, entry := range res.Msg.Entries {
				if entry.Player.Uuid == alice {
					require.Equal(t, want, entry.Value)
					return
				}
			}
			t.Fatal("player missing from public results")
		}
		last := win(6, "ranked", "win-6")
		for _, event := range []*v1.MatchResultEvent{win(1, "casual", "win-1"), win(3, "casual", "win-3"), win(4, "ranked", "win-4"), last} {
			require.NoError(t, s.Ingest(t.Context(), event, false))
		}
		check(profile().Lifetime, 4, 4)

		replayed := proto.CloneOf(last)
		replayed.Result.Winners = nil
		replayed.At = timestamppb.New(start.Add(7 * time.Minute))
		require.NoError(t, s.Ingest(t.Context(), replayed, false))
		check(profile().Lifetime, 4, 4)

		require.NoError(t, s.Ingest(t.Context(), loss, false))
		game := profile()
		check(game.Lifetime, 1, 3)
		check(game.Season, 1, 3)
		boardValue(allTime, "", bestStreak, 3)

		lateWin := win(2, "ranked", "win-2")
		require.NoError(t, s.Ingest(t.Context(), lateWin, false))
		game = profile()
		check(game.Lifetime, 1, 4)
		require.Len(t, game.ModeWinstreaks, 2)
		rankedIdx := slices.IndexFunc(game.ModeWinstreaks, func(mode *v1.ProgressionModeWinstreak) bool { return mode.Mode == "ranked" })
		require.GreaterOrEqual(t, rankedIdx, 0)
		ranked := game.ModeWinstreaks[rankedIdx]
		require.Equal(t, int64(3), ranked.CurrentWinstreak)
		require.Equal(t, int64(3), ranked.BestWinstreak)
		require.Equal(t, int64(3), ranked.SeasonCurrentWinstreak)
		require.Equal(t, int64(3), ranked.SeasonBestWinstreak)
		casual := game.ModeWinstreaks[1-rankedIdx]
		require.Zero(t, casual.CurrentWinstreak)
		require.Equal(t, int64(2), casual.BestWinstreak)

		*now = now.Add(boardCacheTTL)
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			boardValue(period, "", bestStreak, 4)
			boardValue(period, "ranked", currentStreak, 3)
		}

		draw := win(7, "ranked", "draw-7")
		draw.Result.Winners = nil
		require.NoError(t, s.Ingest(t.Context(), draw, false))
		check(profile().Lifetime, 0, 4)
		*now = start.AddDate(0, 0, 1)
		require.NoError(t, s.Ingest(t.Context(), win(8, "ranked", "win-8"), false))
		next := duel(*now, "next-day", "ranked", alice, bob, nil)
		require.NoError(t, s.Ingest(t.Context(), next, false))
		boardValue(daily, "", currentStreak, 1)
		boardValue(allTime, "", currentStreak, 2)
	})
}

func TestWinstreakEqualTimeOrderAndReset(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		winID, lossID := "tie-winner", "tie-loser"
		if stableID("arena-one", winID) > stableID("arena-one", lossID) {
			winID, lossID = lossID, winID
		}
		moment := now.UTC().Truncate(time.Microsecond)
		win := duel(moment.Add(999*time.Nanosecond), winID, "casual", alice, bob, nil)
		loss := duel(moment, lossID, "casual", bob, alice, nil)
		require.NoError(t, s.Ingest(t.Context(), loss, false))
		require.NoError(t, s.Ingest(t.Context(), win, false))
		query := connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice})
		profile, err := s.GetProgressionProfile(t.Context(), query)
		require.NoError(t, err)
		require.Zero(t, profile.Msg.Profile.Games[0].Lifetime[currentStreak])
		require.Equal(t, int64(1), profile.Msg.Profile.Games[0].Lifetime[bestStreak])

		*now = now.Add(time.Second)
		_, err = s.ResetProgression(as(t, "admin"), connect.NewRequest(&v1.ResetProgressionRequest{
			PlayerUuid: alice, Reason: "Reset", IdempotencyKey: "streak-reset",
		}))
		require.NoError(t, err)
		*now = now.Add(time.Second)
		require.NoError(t, s.Ingest(t.Context(), duel(*now, "fresh", "casual", alice, bob, nil), false))
		require.NoError(t, s.Ingest(t.Context(), win, false))
		profile, err = s.GetProgressionProfile(t.Context(), query)
		require.NoError(t, err)
		require.Equal(t, int64(1), profile.Msg.Profile.Games[0].Lifetime[currentStreak])
		require.Equal(t, int64(1), profile.Msg.Profile.Games[0].Lifetime[bestStreak])
	})
}
