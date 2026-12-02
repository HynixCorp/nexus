package progression

import (
	"context"
	"maps"
	"math"
	"slices"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func isRanked(mode string) bool { return strings.Contains(mode, "ranked") }

func eloExpected(rating, opponent int32) float64 {
	return 1 / (1 + math.Pow(10, float64(opponent-rating)/400))
}

func eloUpdate(rating, k int32, scoreMinusExpected float64, opponents int) int32 {
	return min(5000, max(0, rating+int32(math.Round(float64(k)*scoreMinusExpected/float64(opponents)))))
}

func (r RankedRule) proto(state rank, at time.Time) *v1.ProgressionRank {
	state = r.decay(state, at)
	var division string
	if state.Matches >= r.Placements {
		for _, d := range r.Divisions {
			if state.Rating < d.Min {
				break
			}
			division = d.Name
		}
	}
	return &v1.ProgressionRank{GameType: state.Game, Mode: state.Mode, SeasonId: state.Season,
		Rating: state.Rating, Matches: state.Matches, PlacementMatches: r.Placements, Division: division}
}

func (s *Service) rateMatch(tx transaction, m match, active season, players map[string]player, scores []scoreChange) ([]scoreChange, error) {
	rule := s.config.Ranked
	key, kind := m.Game+":"+m.Mode, "rank:"+active.ID
	ids := slices.Sorted(maps.Keys(m.Participants))
	states := make(map[string]rank, len(ids))
	if len(m.Winners) == len(ids) {
		return scores, nil
	}
	for _, id := range ids {
		if _, included := players[id]; !included {
			// Do not retroactively rate a game that straddles an operator reset.
			return scores, nil
		}
		state, found, err := load[rank](tx, kind, id, key)
		if err != nil {
			return nil, err
		}
		if !found {
			state = rank{Game: m.Game, Mode: m.Mode, Season: active.ID, Rating: rule.Base}
		}
		states[id] = rule.decay(state, m.At)
	}
	day, _ := calendar(daily, m.At)
	previous, _ := calendar(daily, m.At.AddDate(0, 0, -1))
	pinned, _, err := load[map[string]int](tx, "rank-review-days", "", key)
	if err != nil {
		return nil, err
	}
	pairs := make(map[string]map[string]map[string]int, len(ids))
	for _, id := range ids {
		counts, _, err := load[map[string]map[string]int](tx, "rank-pairs", id, key)
		if err != nil {
			return nil, err
		}
		if counts == nil {
			counts = make(map[string]map[string]int)
		}
		if counts[day] == nil {
			counts[day] = make(map[string]int)
		}
		// Retain the current and previous day for out-of-order delivery at midnight.
		for date := range counts {
			if date < previous && pinned[date] == 0 {
				delete(counts, date)
			}
		}
		pairs[id] = counts
	}
	draw := len(m.Winners) == 0
	for _, id := range ids {
		state := states[id]
		winner := m.Winners[id]
		var difference float64
		opponents, eligibleOpponents := 0, 0
		for _, other := range ids {
			if other == id || (!draw && m.Winners[other] == winner) {
				continue
			}
			opponents++
			count := pairs[id][day][other]
			if max(count, pairs[other][day][id]) >= rule.PairingsPerDay {
				continue
			}
			eligibleOpponents++
			score := 0.0
			switch {
			case winner:
				score = 1
			case draw:
				score = 0.5
			}
			difference += score - eloExpected(state.Rating, states[other].Rating)
		}
		if eligibleOpponents == 0 {
			continue
		}
		k := rule.K
		if state.Matches < rule.Placements {
			k = rule.PlacementK
		}
		state.Rating = eloUpdate(state.Rating, k, difference, opponents)
		if state.Matches < math.MaxInt32 {
			state.Matches++
		}
		if m.At.After(state.LastMatch) {
			state.LastMatch = m.At
			state.DecayedThrough = time.Time{}
		}
		if err := save(tx, kind, id, key, state); err != nil {
			return nil, err
		}
		if state.Matches >= rule.Placements {
			for _, b := range boards(m.At, active.ID, ratingMetric, m.Game, m.Mode) {
				at := m.At
				if b.Period == seasonal || b.Period == allTime {
					at = state.LastMatch
					if state.DecayedThrough.After(at) {
						at = state.DecayedThrough
					}
				}
				scores = append(scores, scoreChange{b, id, int64(state.Rating), at, scoreLatest})
			}
		}
	}
	// Record each unordered pair once, after both sides rated from the same counts.
	for i, id := range ids {
		for _, other := range ids[i+1:] {
			if !draw && m.Winners[id] == m.Winners[other] {
				continue
			}
			count := max(pairs[id][day][other], pairs[other][day][id])
			if count < rule.PairingsPerDay {
				pairs[id][day][other], pairs[other][day][id] = count+1, count+1
			}
		}
	}
	for _, id := range ids {
		if err := save(tx, "rank-pairs", id, key, pairs[id]); err != nil {
			return nil, err
		}
	}
	return scores, nil
}

// QueueRatings returns effective ratings for a roster in the active ranked
// season. A player without a rating starts at the configured baseline.
func (s *Service) QueueRatings(ctx context.Context, game, mode string, players []string, at time.Time) (map[string]int32, error) {
	result := make(map[string]int32, len(players))
	err := s.store.read(ctx, func(tx transaction) error {
		active, err := seasonAt(tx, at)
		if err != nil {
			return err
		}
		kind, key := "rank:"+active.ID, game+":"+mode
		rows, err := tx.getPlayers(kind, key, players)
		if err != nil {
			return err
		}
		for _, id := range players {
			result[id] = s.config.Ranked.Base
			if row, exists := rows[id]; exists {
				result[id] = s.config.Ranked.decay(row, at).Rating
			}
		}
		return nil
	})
	return result, err
}

// RunRatingDecay materializes effective ratings for competitive season and
// all-time leaderboards. Match placement and profile reads compute decay live.
func (s *Service) RunRatingDecay(ctx context.Context, report func(error)) error {
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := s.decayBoards(ctx, s.now()); err != nil && ctx.Err() == nil {
			report(err)
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	return nil
}

func (s *Service) decayBoards(ctx context.Context, at time.Time) error {
	if s.config.Ranked.DecayPoints == 0 {
		return nil
	}
	var active season
	if err := s.store.read(ctx, func(tx transaction) error {
		var err error
		active, err = seasonAt(tx, at)
		return err
	}); err != nil || active.ID == "" {
		return err
	}
	kind := "rank:" + active.ID
	var cursor documentKey
	for ctx.Err() == nil {
		var keys []documentKey
		err := s.store.read(ctx, func(tx transaction) error {
			var err error
			keys, err = tx.keys(kind, cursor, 128)
			return err
		})
		if err != nil || len(keys) == 0 {
			return err
		}
		err = s.store.write(ctx, func(tx transaction) error {
			var scores []scoreChange
			for _, key := range keys {
				state, found, err := load[rank](tx, kind, key.Player, key.ID)
				if err != nil {
					return err
				}
				decayed := s.config.Ranked.decay(state, at)
				if !found || decayed.Rating == state.Rating {
					continue
				}
				if err := save(tx, kind, key.Player, key.ID, decayed); err != nil {
					return err
				}
				for _, b := range []board{
					{Period: seasonal, Metric: ratingMetric, Bucket: active.ID, Game: state.Game, Key: state.Mode},
					{Period: allTime, Metric: ratingMetric, Game: state.Game, Key: state.Mode},
				} {
					scores = append(scores, scoreChange{b, key.Player, int64(decayed.Rating), decayed.DecayedThrough, scoreLatest})
				}
			}
			return tx.changeScores(scores)
		})
		if err != nil {
			return err
		}
		cursor = keys[len(keys)-1]
	}
	return ctx.Err()
}
