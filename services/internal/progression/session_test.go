package progression

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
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
