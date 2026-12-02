package progression

import "strings"

// A reserved prefix keeps measurements separate from earlier additive totals.
const bestValuePrefix = "best:"

func bestScoreKey(stat, mode string) string { return bestValuePrefix + stat + ":" + mode }

func (b board) isBestStat() bool {
	return b.Metric == statMetric && strings.HasPrefix(b.Key, bestValuePrefix)
}

func bestScores(m match, season, player, stat string, value int64, scores []scoreChange) []scoreChange {
	for _, b := range boards(m.At, season, statMetric, m.Game, bestScoreKey(stat, "")) {
		// The existing descending index ranks negated minimums without a second score table.
		scores = append(scores, scoreChange{Board: b, Player: player, Value: -value, At: m.At, Aggregation: scoreBest})
		if m.Mode != "" {
			b.Key = bestScoreKey(stat, m.Mode)
			scores = append(scores, scoreChange{Board: b, Player: player, Value: -value, At: m.At, Aggregation: scoreBest})
		}
	}
	return scores
}

func lowerPositive(previous, value int64) int64 {
	if previous <= 0 {
		return value
	}
	return min(previous, value)
}

func (s *Service) mergeProfileStats(public map[string]int64, group statGroup) {
	for key, value := range group.Values {
		if stat, best := strings.CutPrefix(key, bestValuePrefix); best {
			if s.config.bestStat(group.Game, stat) {
				public[stat] = lowerPositive(public[stat], value)
			}
		} else if !s.config.bestStat(group.Game, key) {
			public[key] = add(public[key], value)
		}
	}
}
