package economy

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestVerifyLedger(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		ctx := t.Context()
		require.NoError(t, store.transact(ctx, []string{alice}, func(tx transaction) error {
			tx.account(alice).Coins = 73
			return tx.journal(journalEntry{Player: alice, Coins: 73})
		}))
		verify := func() error {
			if s, ok := store.(*MemoryStore); ok {
				return s.VerifyLedger(ctx)
			}
			return VerifyLedger(ctx, store.(*PostgresStore).pool)
		}
		require.NoError(t, verify())
		require.NoError(t, store.transact(ctx, []string{alice}, func(tx transaction) error {
			tx.account(alice).Gems++
			return nil
		}))
		require.Error(t, verify())
	})
}
