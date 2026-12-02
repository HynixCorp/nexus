package progression

import (
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// A reserved prefix keeps measurements separate from earlier additive totals.
const bestValuePrefix = "best:"

func bestScoreKey(stat, mode string) string { return bestValuePrefix + stat + ":" + mode }

func (b board) isBestStat() bool {
	return b.Metric == statMetric && strings.HasPrefix(b.Key, bestValuePrefix)
}

type bestStatFlag struct {
	ServerID, ResultID string
	Game, Mode, Stat   string
	Value, Minimum     int64
	At                 time.Time
}

func (s *Service) filterBestStats(tx transaction, event *v1.MatchResultEvent, m match, player string) error {
	deltas := m.Stats[player]
	_, participated := m.Participants[player]
	for _, stat := range s.config.BestStats[m.Game] {
		value, reported := deltas[stat]
		if !reported {
			continue
		}
		minimum := s.config.bestStatMinimum(m.Game, stat, m.Mode)
		if value < minimum {
			flag := bestStatFlag{
				ServerID: event.ServerId, ResultID: event.Result.ResultId, Game: m.Game, Mode: m.Mode,
				Stat: stat, Value: value, Minimum: minimum, At: m.At,
			}
			if err := save(tx, "best-stat-flag", player, m.ID+":"+stat, flag); err != nil {
				return err
			}
		}
		if !participated || value < minimum {
			delete(deltas, stat)
		}
	}
	return nil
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
			if s.config.IsBestStat(group.Game, stat) {
				public[stat] = lowerPositive(public[stat], value)
			}
		} else if !s.config.IsBestStat(group.Game, key) {
			public[key] = add(public[key], value)
		}
	}
}
