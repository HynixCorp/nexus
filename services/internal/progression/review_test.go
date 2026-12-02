package progression

import (
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
)

func TestRankedHoldAndDisposition(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, clock := testService(t, store, nil)
		ratings := func() map[string]int32 {
			got, err := s.QueueRatings(t.Context(), "duels", "ranked", []string{alice, bob}, *clock)
			require.NoError(t, err)
			return got
		}
		for _, decision := range []string{"confirm", "clear"} {
			before := ratings()
			event := duel(*clock, decision, "ranked", alice, bob, nil)
			event.Result.ReviewParticipantUuid = alice
			require.NoError(t, s.Ingest(t.Context(), event, true))
			require.Equal(t, before, ratings())
			*clock = clock.Add(time.Minute)
			r := connect.NewRequest(&v1.ReviewRankedResultRequest{ServerId: event.ServerId, ResultId: event.Result.ResultId, Decision: decision, Reason: "reviewed evidence"})
			_, err := s.ReviewRankedResult(as(t, "server"), r)
			require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
			for range 2 {
				_, err = s.ReviewRankedResult(as(t, "admin"), r)
				require.NoError(t, err)
			}
			after := ratings()
			if decision == "confirm" {
				require.Equal(t, before, after)
			} else {
				require.Equal(t, before[alice]+24, after[alice])
				require.Equal(t, before[bob]-24, after[bob])
			}
			require.NoError(t, s.Ingest(t.Context(), event, true))
			require.Equal(t, after, ratings())
			r.Msg.Decision = map[string]string{"clear": "confirm", "confirm": "clear"}[decision]
			_, err = s.ReviewRankedResult(as(t, "admin"), r)
			require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		}
	})
}

func TestLateClearRespectsOriginalDayPairingLimit(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, func(c *Config) { c.Ranked.PairingsPerDay = 1 })
		ordinary := duel(*at, "credited", "ranked", alice, bob, nil)
		held := duel(*at, "held", "ranked", alice, bob, nil)
		held.Result.ReviewParticipantUuid = alice
		require.NoError(t, s.Ingest(t.Context(), ordinary, true))
		require.NoError(t, s.Ingest(t.Context(), held, true))
		*at = at.AddDate(0, 0, 4)
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "later", "ranked", alice, bob, nil), true))
		ratings := func() map[string]int32 {
			r, err := s.QueueRatings(t.Context(), "duels", "ranked", []string{alice, bob}, *at)
			require.NoError(t, err)
			return r
		}
		before := ratings()
		_, err := s.ReviewRankedResult(as(t, "admin"), connect.NewRequest(&v1.ReviewRankedResultRequest{ServerId: held.ServerId, ResultId: "held", Decision: "clear", Reason: "legitimate"}))
		require.NoError(t, err)
		require.Equal(t, before, ratings())
	})
}
