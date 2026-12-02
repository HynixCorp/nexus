package progression

import (
	"encoding/json"
	"io"
	"log/slog"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
)

func TestArchiveBackfill(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		pg, ok := store.(postgresStore)
		if !ok {
			t.Skip("PlayerService's archive is persisted in PostgreSQL")
		}
		s, _, now := testService(t, store, nil)
		_, err := pg.pool.Exec(t.Context(), `CREATE TABLE match_results
			(id text PRIMARY KEY, group_id text NOT NULL, document jsonb NOT NULL)`)
		require.NoError(t, err)
		archived := duel(now.Add(-14*24*time.Hour), "archived", "ranked", alice, bob, map[string]int64{"wins": 11})
		recents := duel(now.Add(-time.Hour), "recent", "casual", alice, bob, map[string]int64{"wins": 1})
		previous := duel(now.Add(-time.Minute), "previously-counted", "casual", carol, bob, map[string]int64{"wins": 9})
		require.NoError(t, store.write(t.Context(), func(tx transaction) error {
			if err := save(tx, "player", carol, "", player{Name: "Returning Player"}); err != nil {
				return err
			}
			if err := accumulate(tx, "stats", carol, "duels:casual", "duels", "casual", map[string]int64{"wins": 9}); err != nil {
				return err
			}
			return save(tx, "match", "", stableID(previous.ServerId, previous.Result.ResultId), true)
		}))
		for _, event := range []*v1.MatchResultEvent{archived, recents, previous} {
			raw, err := json.Marshal(event)
			require.NoError(t, err)
			_, err = pg.pool.Exec(t.Context(), "INSERT INTO match_results VALUES ($1, $2, $3)",
				event.Result.ResultId, event.Result.GameType, raw)
			require.NoError(t, err)
		}
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		for range 2 {
			require.NoError(t, s.backfillArchive(t.Context(), pg.pool, log))
		}
		require.NoError(t, s.Ingest(t.Context(), archived, true))
		res, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		p := res.Msg.Profile
		require.Equal(t, int64(11), p.Games[0].Lifetime["wins"])
		require.Equal(t, int64(1), p.Games[0].Lifetime[bestStreak])
		require.Empty(t, p.Games[0].Season)
		require.Zero(t, p.Level.TotalXp)
		require.Empty(t, p.Ranks)
		require.Equal(t, int32(2), p.Achievements[0].Tier)
		require.NoError(t, s.Ingest(t.Context(), previous, true))
		res, err = s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: carol}))
		require.NoError(t, err)
		require.Equal(t, int64(9), res.Msg.Profile.Games[0].Lifetime["wins"])
		require.Equal(t, int64(1), res.Msg.Profile.Games[0].Lifetime[bestStreak])
		outbox, err := store.pending(t.Context(), *now, 10)
		require.NoError(t, err)
		require.Empty(t, outbox)
	})
}
