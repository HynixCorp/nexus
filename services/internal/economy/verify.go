package economy

import (
	"context"
	"fmt"

	"github.com/jackc/pgx/v5/pgxpool"
)

// VerifyLedger compares every wallet to its journal and checks that postings
// balance per currency. A single statement sees one consistent snapshot, even
// on a live primary. Opening this connection never runs migrations.
func VerifyLedger(ctx context.Context, pool *pgxpool.Pool) error {
	var mismatches, unbalanced int64
	err := pool.QueryRow(ctx, `WITH balances AS (
		SELECT player_uuid, SUM(coins) AS coins, SUM(gems) AS gems
		FROM economy_journal GROUP BY player_uuid
	)
	SELECT (SELECT count(*) FROM economy_accounts a FULL JOIN balances b USING (player_uuid)
		WHERE a.player_uuid IS NULL OR a.coins < 0 OR a.gems < 0
		OR a.coins <> coalesce(b.coins, 0) OR a.gems <> coalesce(b.gems, 0)),
		(SELECT count(*) FROM (SELECT currency FROM economy_postings GROUP BY currency
		HAVING sum(amount) <> 0) imbalances)`).Scan(&mismatches, &unbalanced)
	if err != nil {
		return fmt.Errorf("reading economy ledger: %w", err)
	}
	if mismatches != 0 || unbalanced != 0 {
		return fmt.Errorf("ledger mismatch: %d wallet(s), %d unbalanced currency total(s)", mismatches, unbalanced)
	}
	return nil
}

// VerifyLedger reconciles local development wallets with their journal entries.
func (s *MemoryStore) VerifyLedger(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	type balance struct{ coins, gems int64 }
	balances := make(map[string]balance)
	for _, e := range s.ledger {
		if err := ctx.Err(); err != nil {
			return err
		}
		b := balances[e.Player]
		balances[e.Player] = balance{b.coins + e.Coins, b.gems + e.Gems}
		if s.accounts[e.Player] == nil {
			return fmt.Errorf("journal has an entry without a wallet")
		}
	}
	for id, a := range s.accounts {
		if a.Coins < 0 || a.Gems < 0 || (balance{a.Coins, a.Gems}) != balances[id] {
			return fmt.Errorf("wallet differs from journal")
		}
	}
	return ctx.Err()
}
