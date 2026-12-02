package economy

import (
	"context"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/stretchr/testify/require"
)

func TestActiveSupporters(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		now := s.now()
		expiry := now.Add(time.Minute)
		grant := func(ctx context.Context) error {
			return store.transact(ctx, []string{alice, bob}, func(tx transaction) error {
				tx.account(alice).Entitlements["monthly"] = entitlement{RankID: "beacon", Expires: expiry}
				tx.account(alice).Entitlements["lifetime"] = entitlement{RankID: "lantern"}
				tx.account(bob).Entitlements["pass"] = entitlement{SeasonID: "season-1"}
				return nil
			})
		}
		checkActive := func(ctx context.Context) {
			active, err := s.ActiveSupporters(ctx, []string{alice, bob, carol}, now)
			require.NoError(t, err)
			require.Len(t, active, 1)
			require.True(t, active[alice].GetSupporter().GetQueuePriority())
			require.Equal(t, int32(2), active[alice].GetSupporter().GetExtraPrivateGameSlots())
			require.True(t, expiry.Equal(active[alice].GetSupporterExpiresAt().AsTime()))
		}
		if pg, ok := store.(*PostgresStore); ok {
			// A quota check in a metadata transaction must see that same
			// transaction's state and never need a second pool connection.
			require.NoError(t, pgx.BeginFunc(t.Context(), pg.pool, func(tx pgx.Tx) error {
				ctx := WithBillingTransaction(t.Context(), tx)
				if err := grant(ctx); err != nil {
					return err
				}
				checkActive(ctx)
				return nil
			}))
		} else {
			require.NoError(t, grant(t.Context()))
			checkActive(t.Context())
		}
		checkActive(t.Context())
		active, err := s.ActiveSupporters(t.Context(), []string{alice}, expiry)
		require.NoError(t, err)
		require.False(t, active[alice].GetSupporter().GetQueuePriority())
		require.Equal(t, int32(1), active[alice].GetSupporter().GetExtraPrivateGameSlots())
		require.Nil(t, active[alice].GetSupporterExpiresAt())
	})
}
