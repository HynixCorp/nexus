package progression

import (
	"cmp"
	"slices"
	"strconv"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	currentStreak  = "current_winstreak"
	bestStreak     = "best_winstreak"
	streakRevision = "winstreaks"
)

type streakOutcome struct {
	At  time.Time
	ID  string
	Won bool
}

func compareOutcome(a, b streakOutcome) int {
	return cmp.Or(a.At.Compare(b.At), cmp.Compare(a.ID, b.ID))
}

type streakState struct {
	Game, Mode    string
	Last          streakOutcome
	Current, Best int64
}

func (s *streakState) append(outcome streakOutcome) {
	s.Last = outcome
	if outcome.Won {
		s.Current = add(s.Current, 1)
		s.Best = max(s.Best, s.Current)
	} else {
		s.Current = 0
	}
}

func isStreak(stat string) bool { return stat == currentStreak || stat == bestStreak }

func streakKind(period v1.ProgressionPeriod, bucket string) string {
	return "streak:" + strconv.Itoa(int(period)) + ":" + bucket
}

func streakScoreKey(stat, mode string) string {
	if mode == "" {
		return stat
	}
	return stat + ":" + mode
}

func streakMatch(tx transaction, m match, active season, player string, scores []scoreChange) ([]scoreChange, error) {
	outcome := streakOutcome{At: m.At, ID: m.ID, Won: m.Winners[player]}
	inserted, err := tx.insertOutcome(player, m.Game, m.Mode, outcome)
	if err != nil || !inserted {
		return scores, err
	}
	scores, err = updateStreak(tx, player, m.Game, "", outcome, active, scores)
	if err != nil || m.Mode == "" {
		return scores, err
	}
	return updateStreak(tx, player, m.Game, m.Mode, outcome, active, scores)
}

func updateStreak(tx transaction, player, game, mode string, outcome streakOutcome, active season, scores []scoreChange) ([]scoreChange, error) {
	key := game + ":" + mode
	for _, b := range boards(outcome.At, active.ID, statMetric, game, streakScoreKey(currentStreak, mode)) {
		kind := streakKind(b.Period, b.Bucket)
		state, exists, err := load[streakState](tx, kind, player, key)
		if err != nil {
			return nil, err
		}
		if !exists {
			state = streakState{Game: game, Mode: mode}
		}
		if !exists || compareOutcome(outcome, state.Last) > 0 {
			state.append(outcome)
		} else {
			// Late results can split an existing record streak or bridge two
			// wins. Rebuild only the affected scopes and calendar buckets.
			from, until := streakBounds(b, active, outcome.At)
			history, err := tx.streakHistory(player, game, mode, from, until)
			if err != nil {
				return nil, err
			}
			state = streakState{Game: game, Mode: mode}
			for _, prior := range history {
				state.append(prior)
			}
		}
		if err := save(tx, kind, player, key, state); err != nil {
			return nil, err
		}
		scores = append(scores, scoreChange{b, player, state.Current, state.Last.At, scoreLatest})
		b.Key = streakScoreKey(bestStreak, mode)
		scores = append(scores, scoreChange{b, player, state.Best, state.Last.At, scoreLatest})
	}
	return scores, nil
}

func streakBounds(b board, active season, at time.Time) (time.Time, time.Time) {
	switch b.Period {
	case allTime:
		return time.Time{}, time.Time{}
	case seasonal:
		return active.Start, active.End
	default:
		start, _ := time.Parse(time.DateOnly, b.Bucket)
		_, end := calendar(b.Period, at)
		return start, end
	}
}

// Updating the version in the same transaction as the score correction keeps
// cached streak boards consistent with profiles and personal rank, across replicas.
func changeMatchScores(tx transaction, scores []scoreChange) error {
	if err := tx.changeScores(scores); err != nil {
		return err
	}
	if !slices.ContainsFunc(scores, func(c scoreChange) bool { return c.Aggregation == scoreLatest && c.Board.Metric == statMetric }) {
		return nil
	}
	revision, _, err := load[int64](tx, "revision", "", streakRevision)
	if err != nil {
		return err
	}
	return save(tx, "revision", "", streakRevision, revision+1)
}
