package economy

import (
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestSessionCreditSharesMatchCapAndUsesObservedDuration(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		s.config.DailyCoinCap = 20
		s.config.MatchRewards["kitpvp"] = MatchReward{Participation: 8, Win: 100, MinimumSeconds: 45}
		now := time.Date(2026, 12, 2, 12, 1, 8, 0, time.UTC)
		s.now = func() time.Time { return now }
		ctx := t.Context()
		require.NoError(t, s.CreditMatch(ctx, &v1.MatchResultEvent{
			ServerId: "match-1", At: timestamppb.New(now.Add(-time.Minute)), Result: &v1.MatchResult{
				ResultId: "match", GameType: "uhc", DurationSeconds: 60, Participants: []*v1.PlayerRef{{Uuid: alice}},
			},
		}))
		session := &v1.VerifiedSessionResult{
			ServerId: "kitpvp-one", GameType: "kitpvp", Mode: "ffa", WindowStart: timestamppb.New(now.Truncate(time.Minute).Add(-time.Minute)),
			Players: map[string]*v1.SessionPlayerResult{
				alice: {PresentSeconds: 45, Stats: &v1.StatDeltas{Deltas: map[string]int64{"kills": 2}}},
				bob:   {PresentSeconds: 44, Stats: &v1.StatDeltas{Deltas: map[string]int64{"kills": 2}}},
				carol: {PresentSeconds: 60, Stats: &v1.StatDeltas{Deltas: map[string]int64{"kills": 2}}},
			},
		}
		require.NoError(t, s.CreditSession(ctx, session))
		require.NoError(t, s.CreditSession(ctx, session))
		balance(t, store, alice, 20, 0)
		balance(t, store, bob, 0, 0)
		balance(t, store, carol, 8, 0)
	})
}
