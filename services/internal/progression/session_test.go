package progression

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestSessionStatsAndDurationQualifiedProgression(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, func(cfg *Config) {
			cfg.Quests = []QuestRule{
				{ID: "prison-daily", Name: "Mine ore", Period: "daily", Goal: Goal{Game: "prison", Stat: "blocks_mined"}, Target: 3, Reward: Reward{Coins: 1}},
				{ID: "prison-weekly", Name: "Mine more ore", Period: "weekly", Goal: Goal{Game: "prison", Stat: "blocks_mined"}, Target: 6, Reward: Reward{Coins: 1}},
			}
			cfg.DefaultXP.PerStat = map[string]int64{"blocks_mined": 5}
			cfg.Achievements = []AchievementRule{
				{ID: "ore", Name: "Mine ore", Goal: Goal{Game: "prison", Stat: "blocks_mined"}, Tiers: []int64{2, 5}},
			}
		})
		start := now.Truncate(time.Hour).Add(10 * time.Minute)
		*now = start.Add(2 * time.Minute)
		event := &v1.VerifiedSessionResult{
			ServerId: "prison-1", GameType: "prison", Mode: "session", WindowStart: timestamppb.New(start),
			Players: map[string]*v1.SessionPlayerResult{
				alice: {PresentSeconds: 50, PlayerName: "Miner", Stats: &v1.StatDeltas{Deltas: map[string]int64{"blocks_mined": 3, "current_winstreak": 8}}},
				bob:   {PresentSeconds: 15, Stats: &v1.StatDeltas{Deltas: map[string]int64{"blocks_mined": 2}}},
			},
		}
		require.NoError(t, s.IngestSession(t.Context(), event))
		require.NoError(t, s.IngestSession(t.Context(), event))
		board, err := s.GetProgressionLeaderboard(t.Context(), connect.NewRequest(&v1.GetProgressionLeaderboardRequest{
			Period: v1.ProgressionPeriod_PROGRESSION_PERIOD_ALL_TIME, GameType: "prison", StatKey: "blocks_mined",
		}))
		require.NoError(t, err)
		require.Len(t, board.Msg.Entries, 2)
		require.Equal(t, "Miner", board.Msg.Entries[0].Player.Name)
		require.EqualValues(t, 3, board.Msg.Entries[0].Value)
		require.EqualValues(t, 2, board.Msg.Entries[1].Value)

		require.NoError(t, store.read(t.Context(), func(tx transaction) error {
			qualified, _, err := load[player](tx, "player", alice, "")
			require.NoError(t, err)
			require.EqualValues(t, 15, qualified.XP)
			short, _, err := load[player](tx, "player", bob, "")
			require.NoError(t, err)
			require.Zero(t, short.XP)
			active, err := seasonAt(tx, start.Add(time.Minute))
			require.NoError(t, err)
			require.NotEmpty(t, active.ID)
			passXP, _, err := load[int64](tx, "pass-xp", alice, active.ID)
			require.NoError(t, err)
			require.EqualValues(t, 15, passXP)
			tier, _, err := load[int32](tx, "achievement", alice, "ore")
			require.NoError(t, err)
			require.EqualValues(t, 1, tier)
			return nil
		}))
		quests, err := s.GetQuests(as(t, "lobby"), connect.NewRequest(&v1.GetQuestsRequest{ActorUuid: alice, GameType: "prison"}))
		require.NoError(t, err)
		for _, quest := range quests.Msg.Quests {
			require.EqualValues(t, 3, quest.Progress)
		}
		require.Len(t, quests.Msg.Quests, 2)
	})
}

func TestSessionPlayRejectsPrisonReconnectsAndCapsQualifiedWindows(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, func(cfg *Config) {
			cfg.Quests = []QuestRule{
				{ID: "play", Name: "Play matches", Period: "daily", Goal: Goal{Stat: "games_played"}, Target: 100, Reward: Reward{Coins: 1}},
			}
			cfg.DefaultXP.MinSeconds = 15 // A permissive match rule cannot admit short session rewards.
		})
		*now = now.UTC().Truncate(24 * time.Hour).Add(3 * time.Hour)
		report := func(game, stat string, duration, count int64) {
			*now = now.Add(time.Minute)
			require.NoError(t, s.IngestSession(t.Context(), &v1.VerifiedSessionResult{
				ServerId: game + "-realm", GameType: game, Mode: "session", WindowStart: timestamppb.New(now.Add(-time.Minute)),
				Players: map[string]*v1.SessionPlayerResult{
					alice: {PresentSeconds: duration, Stats: &v1.StatDeltas{Deltas: map[string]int64{stat: count}}},
				},
			}))
		}
		quest := func(want int) {
			quests, err := s.GetQuests(as(t, "lobby"), connect.NewRequest(&v1.GetQuestsRequest{ActorUuid: alice}))
			require.NoError(t, err)
			require.Len(t, quests.Msg.Quests, 1)
			require.EqualValues(t, want, quests.Msg.Quests[0].Progress)
		}
		xp := func(want int) {
			require.NoError(t, store.read(t.Context(), func(tx transaction) error {
				p, _, err := load[player](tx, "player", alice, "")
				require.EqualValues(t, want, p.XP)
				return err
			}))
		}
		for range 15 {
			report("prison", "games_played", 60, 1)
		}
		report("prison", "active_sessions", 44, 1)
		report("kitpvp", "games_played", 44, 1)
		quest(0)
		xp(0)
		for range sessionDailyPlays - 1 {
			report("prison", "active_sessions", 45, 64)
		}
		report("skyblock", "games_played", 60, 4)
		report("kitpvp", "games_played", 60, 1)
		quest(sessionDailyPlays)
		xp(30 * sessionDailyPlays)
		*now = now.Add(24 * time.Hour)
		report("kitpvp", "games_played", 60, 1)
		quest(1)
		xp(30 * (sessionDailyPlays + 1))
	})
}

func TestSessionReceiptRetentionAndReplay(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		*now = now.Truncate(time.Minute)
		start := *now
		event := &v1.VerifiedSessionResult{
			ServerId: "realm", GameType: "skyblock", Mode: "session", WindowStart: timestamppb.New(start.Add(-time.Minute)),
			Players: map[string]*v1.SessionPlayerResult{
				alice: {PresentSeconds: 60, Stats: &v1.StatDeltas{Deltas: map[string]int64{"games_played": 1}}},
			},
		}
		ctx := t.Context()
		require.NoError(t, s.IngestSession(ctx, event))
		id := "session:" + sessionresult.ID(event)
		check := func(want bool) {
			require.NoError(t, store.read(ctx, func(tx transaction) error {
				_, present, err := load[time.Time](tx, "session", "", id)
				require.NoError(t, err)
				require.Equal(t, want, present)
				_, present, err = load[int](tx, "session-day", alice, start.Format(time.DateOnly))
				require.Equal(t, want, present)
				return err
			}))
		}
		*now = start.Add(sessionresult.MaxEventAge)
		require.NoError(t, s.pruneSessions(ctx))
		check(true)
		require.NoError(t, s.IngestSession(ctx, event))
		*now = start.Add(sessionReceiptRetention + 24*time.Hour)
		require.NoError(t, s.pruneSessions(ctx))
		check(false)
		require.ErrorIs(t, s.IngestSession(ctx, event), matchresult.ErrInvalid)
	})
}
