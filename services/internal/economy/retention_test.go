package economy

import (
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestMatchClaimRetention(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		now := s.now()
		old := now.Add(-matchClaimRetention - time.Hour)
		recent := now.Add(-matchRewardMaxAge)
		claim := func(id string, at time.Time) bool {
			t.Helper()
			var first bool
			require.NoError(t, store.transact(ctx, []string{alice}, func(tx transaction) error {
				var err error
				first, err = tx.claimMatch("game-1:"+id, at)
				return err
			}))
			return first
		}
		require.True(t, claim("expired", old))
		require.True(t, claim("recent", recent))
		require.NoError(t, s.pruneMatchClaims(ctx, now))
		require.False(t, claim("recent", recent))
		err := s.CreditMatch(ctx, &v1.MatchResultEvent{ServerId: "game-1", At: timestamppb.New(old), Result: &v1.MatchResult{
			ResultId: "expired", GameType: "uhc", DurationSeconds: 60, Participants: []*v1.PlayerRef{{Uuid: alice}},
		}})
		require.ErrorIs(t, err, errInvalid)
		balance(t, store, alice, 0, 0)
		require.True(t, claim("expired", old), "expired row was pruned")
	})
}
