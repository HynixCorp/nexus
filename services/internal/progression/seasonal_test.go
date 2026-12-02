package progression

import (
	"context"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestSeasonalXPStaysWithinFarmingRules(t *testing.T) {
	rule := XPRule{MinSeconds: 30, MinParticipants: 2, DailySoftCap: 20, AfterCapPercent: 10,
		PerStat: map[string]int64{"wins": 10}}
	stats := map[string]int64{"wins": 1}
	require.EqualValues(t, 0, rule.creditSeasonal(29, 5, stats, 0, 2))
	require.EqualValues(t, 0, rule.creditSeasonal(90, 1, stats, 0, 2))
	require.EqualValues(t, 20, rule.creditSeasonal(90, 2, stats, 0, 2))
	require.EqualValues(t, 11, rule.creditSeasonal(90, 2, stats, 10, 2))
	require.EqualValues(t, 2, rule.creditSeasonal(90, 2, stats, 20, 2))
	require.EqualValues(t, rule.credit(90, 2, stats, 10), rule.creditSeasonal(90, 2, stats, 10, 1))
}

func TestSeasonalXPVerifiedIngestion(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, clock := testService(t, store, nil)
		*clock = time.Now().UTC().Truncate(time.Second)
		var asOf time.Time
		s.UseSeasonalXP(func(_ context.Context, game, mode string, at time.Time) (int64, error) {
			asOf = at
			require.Equal(t, "duels/casual", game+"/"+mode)
			return 2, nil
		})
		event := &v1.MatchResultEvent{
			ServerId: "duels-casual-1", At: timestamppb.New(*clock),
			Result: &v1.MatchResult{ResultId: "season-boost-test", GameType: "duels", Mode: "casual", DurationSeconds: 15},
		}
		require.NoError(t, s.Ingest(t.Context(), event, true))
		require.True(t, asOf.Equal(*clock))
	})
}
