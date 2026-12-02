package controlplane

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestLegacyPlayerStatsExcludeConfiguredMinimums(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		cfg, err := progression.LoadConfig(`{"bestStats":{"races":["best_time_ms","best_lap_ms"]}}`)
		require.NoError(t, err)
		s.UseMinimumStats(cfg.IsBestStat)
		ctx := t.Context()
		require.NoError(t, store.Write(ctx, func(tx transaction) error {
			return put(tx, playerStats, statID("races", ownerID), "races", map[string]int64{"best_time_ms": 85000})
		}))
		for _, id := range []string{"race-1", "race-2"} {
			require.NoError(t, s.ingestVerifiedMatch(ctx, &v1.MatchResultEvent{
				ServerId: "arena", At: timestamppb.New(time.Now()),
				Result: &v1.MatchResult{
					ResultId: id, GameType: "races", Mode: "boat",
					Participants: []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: otherID}},
					Stats: map[string]*v1.StatDeltas{
						ownerID: {Deltas: map[string]int64{"finishes": 1, "best_time_ms": 9000, "best_lap_ms": 3000}},
					},
				},
			}))
		}
		require.NoError(t, store.Read(ctx, func(tx transaction) error {
			stats, _, err := get[map[string]int64](tx, playerStats, statID("races", ownerID))
			require.NoError(t, err)
			require.Equal(t, map[string]int64{"finishes": 2, "best_time_ms": 85000}, stats)
			return nil
		}))
		stats, err := s.GetStats(ctx, connect.NewRequest(&v1.GetStatsRequest{Uuid: ownerID, GameType: "races"}))
		require.NoError(t, err)
		require.Len(t, stats.Msg.Stats.Stats, 1)
		require.Equal(t, "finishes", stats.Msg.Stats.Stats[0].Key)
		require.Equal(t, int64(2), stats.Msg.Stats.Stats[0].Value)
		board, err := s.Leaderboard(ctx, connect.NewRequest(&v1.LeaderboardRequest{GameType: "races", StatKey: "best_time_ms"}))
		require.NoError(t, err)
		require.Empty(t, board.Msg.Entries)
	})
}
