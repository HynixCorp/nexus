package progression

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestRankedPairingLimitPerUTCDay(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, func(c *Config) { c.Ranked.PairingsPerDay = 2 })
		first := *at
		play := func(id, winner, loser string) {
			require.NoError(t, s.Ingest(t.Context(), duel(*at, id, "ranked", winner, loser, nil), true))
			*at = at.Add(time.Second)
		}
		ratings := func() map[string]int32 {
			got, err := s.QueueRatings(t.Context(), "duels", "ranked", []string{alice, bob, carol}, *at)
			require.NoError(t, err)
			return got
		}
		play("first", alice, bob)
		play("second", alice, bob)
		limited := ratings()
		play("repeat", bob, alice)
		require.Equal(t, limited, ratings())
		play("different", alice, carol)
		require.Greater(t, ratings()[alice], limited[alice])

		*at = first.AddDate(0, 0, 1)
		before := ratings()
		play("tomorrow", bob, alice)
		require.Greater(t, ratings()[bob], before[bob])
	})
}
