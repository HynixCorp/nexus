package progression

import (
	"fmt"
	"maps"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"
)

type outcomeKey struct {
	Player, ID string
}

type storedOutcome struct {
	Game, Mode string
	streakOutcome
}

func (m *memoryTx) insertOutcome(player, game, mode string, outcome streakOutcome) (bool, error) {
	k := outcomeKey{player, outcome.ID}
	if _, exists := m.outcomes[k]; exists {
		return false, nil
	}
	m.outcomes[k] = storedOutcome{game, mode, outcome}
	return true, nil
}

func (m *memoryTx) removeOutcomes(player string) {
	maps.DeleteFunc(m.outcomes, func(k outcomeKey, _ storedOutcome) bool { return k.Player == player })
}

func (m *memoryTx) streakHistory(player, game, mode string, from, until time.Time) ([]streakOutcome, error) {
	var result []streakOutcome
	for key, outcome := range m.outcomes {
		if key.Player == player && outcome.Game == game && (mode == "" || outcome.Mode == mode) &&
			(from.IsZero() || !outcome.At.Before(from)) && (until.IsZero() || outcome.At.Before(until)) {
			result = append(result, outcome.streakOutcome)
		}
	}
	slices.SortFunc(result, compareOutcome)
	return result, nil
}

func (p postgresTx) insertOutcome(player, game, mode string, outcome streakOutcome) (bool, error) {
	tag, err := p.tx.Exec(p.ctx, `INSERT INTO progression_streak_outcomes (player,game,mode,event_at,match_id,won)
		VALUES ($1,$2,$3,$4,$5,$6) ON CONFLICT (player,match_id) DO NOTHING`,
		player, game, mode, outcome.At, outcome.ID, outcome.Won)
	return tag.RowsAffected() == 1, err
}

func (p postgresTx) streakHistory(player, game, mode string, from, until time.Time) ([]streakOutcome, error) {
	query := "SELECT event_at, match_id, won FROM progression_streak_outcomes WHERE player=$1 AND game=$2"
	args := []any{player, game}
	if mode != "" {
		query += " AND mode=$3"
		args = append(args, mode)
	}
	if !from.IsZero() {
		args = append(args, ceilMicrosecond(from))
		query += fmt.Sprintf(" AND event_at >= $%d", len(args))
	}
	if !until.IsZero() {
		args = append(args, ceilMicrosecond(until))
		query += fmt.Sprintf(" AND event_at < $%d", len(args))
	}
	rows, err := p.tx.Query(p.ctx, query+" ORDER BY event_at, match_id", args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[streakOutcome])
}

// Streak events have microsecond precision. Round range boundaries upward so
// PostgreSQL and memory select the same events for sub-microsecond seasons.
func ceilMicrosecond(t time.Time) time.Time {
	base := t.Truncate(time.Microsecond)
	if base.Before(t) {
		return base.Add(time.Microsecond)
	}
	return base
}
