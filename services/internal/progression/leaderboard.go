package progression

import (
	"cmp"
	"context"
	"maps"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	boardCacheTTL = 15 * time.Second
	maxTop        = 100
)

func (s *Service) GetProgressionLeaderboard(ctx context.Context, req *connect.Request[v1.GetProgressionLeaderboardRequest]) (*connect.Response[v1.GetProgressionLeaderboardResponse], error) {
	id, err := optionalActor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	limit := int(cmp.Or(req.Msg.Limit, 10))
	if limit < 1 || limit > maxTop {
		return nil, invalid("limit must be between 1 and 100")
	}
	var reply v1.GetProgressionLeaderboardResponse
	at := s.now()
	err = s.store.read(ctx, func(tx transaction) error {
		b, err := s.boardFor(tx, req.Msg, at)
		if err != nil {
			return err
		}
		// Games can publish new stat keys. Resolve a board against the score
		// index before doing a ranked read for a caller-supplied key.
		known, err := tx.hasScores(b)
		if err != nil || !known {
			return err
		}
		top, err := s.top(tx, b, at)
		if err != nil {
			return err
		}
		for index, entry := range top[:min(limit, len(top))] {
			entry.Rank = int64(index + 1)
			reply.Entries = append(reply.Entries, s.boardEntry(b, entry))
		}
		if id != "" {
			own, err := tx.myRank(b, id)
			if err != nil {
				return err
			}
			if own != nil {
				reply.MyRank = s.boardEntry(b, *own)
			}
		}
		return nil
	})
	return respond(&reply, err)
}

func (s *Service) boardFor(tx transaction, msg *v1.GetProgressionLeaderboardRequest, at time.Time) (board, error) {
	b := board{Period: cmp.Or(msg.Period, allTime), Metric: cmp.Or(msg.Metric, statMetric), Game: msg.GameType}
	if b.Period != seasonal && msg.SeasonId != "" {
		return b, invalid("season_id requires the season period")
	}
	switch b.Period {
	case daily, weekly, monthly:
		b.Bucket, _ = calendar(b.Period, at)
	case seasonal:
		season, err := requireSeason(tx, msg.SeasonId, at)
		if err != nil {
			return b, err
		}
		b.Bucket = season.ID
	case allTime:
	default:
		return b, invalid("invalid leaderboard period")
	}
	switch b.Metric {
	case statMetric:
		b.Key = msg.StatKey
		if !labelPattern.MatchString(b.Game) || !statPattern.MatchString(b.Key) {
			return b, invalid("a game and stat key are required")
		}
		if b.Game == parkourGame && b.Key == parkourStat {
			if !coursePattern.MatchString(msg.Mode) {
				return b, invalid("a parkour course ID is required")
			}
			b.Key = parkourKey(msg.Mode)
		} else if s.config.IsBestStat(b.Game, b.Key) {
			if msg.Mode != "" && !labelPattern.MatchString(msg.Mode) {
				return b, invalid("invalid best stat leaderboard mode")
			}
			b.Key = bestScoreKey(b.Key, msg.Mode)
		} else if msg.Mode != "" {
			if !labelPattern.MatchString(msg.Mode) || !isStreak(msg.StatKey) {
				return b, invalid("only streak and best stat leaderboards support a mode")
			}
			b.Key = streakScoreKey(msg.StatKey, msg.Mode)
		}
	case ratingMetric:
		b.Key = msg.Mode
		if !labelPattern.MatchString(b.Game) || !labelPattern.MatchString(b.Key) || !isRanked(b.Key) || msg.StatKey != "" {
			return b, invalid("a game and ranked mode are required")
		}
	case levelMetric:
		if b.Game != "" || msg.Mode != "" || msg.StatKey != "" {
			return b, invalid("level leaderboards are network-wide")
		}
	default:
		return b, invalid("invalid leaderboard metric")
	}
	return b, nil
}

func (s *Service) top(tx transaction, b board, at time.Time) ([]score, error) {
	if b.isParkour() || b.isBestStat() {
		return tx.top(b, maxTop)
	}
	revision, err := tx.visibilityRevision()
	if err != nil {
		return nil, err
	}
	stat, _, _ := strings.Cut(b.Key, ":")
	var streaks int64
	if b.Metric == statMetric && isStreak(stat) {
		streaks, _, err = load[int64](tx, "revision", "", streakRevision)
		if err != nil {
			return nil, err
		}
	}
	s.cache.mu.Lock()
	saved, exists := s.cache.entries[b]
	s.cache.mu.Unlock()
	if exists && saved.revision == revision && saved.streaks == streaks && at.Before(saved.expires) {
		return saved.scores, nil
	}
	result, err := tx.top(b, maxTop)
	if err != nil || len(result) == 0 {
		return result, err
	}
	s.cache.mu.Lock()
	defer s.cache.mu.Unlock()
	if len(s.cache.entries) >= 512 {
		maps.DeleteFunc(s.cache.entries, func(_ board, v cachedBoard) bool { return !at.Before(v.expires) })
	}
	if len(s.cache.entries) < 512 {
		s.cache.entries[b] = cachedBoard{scores: result, revision: revision, streaks: streaks, expires: at.Add(boardCacheTTL)}
	}
	return result, nil
}

func (s *Service) boardEntry(b board, entry score) *v1.ProgressionLeaderboardEntry {
	value := entry.Value
	switch {
	case b.isParkour() || b.isBestStat():
		value = -value
	case b.Metric == levelMetric:
		value = int64(s.config.levelFor(value).Level)
	}
	return &v1.ProgressionLeaderboardEntry{Player: &v1.PlayerRef{Uuid: entry.Player, Name: entry.Name}, Value: value, Rank: entry.Rank}
}
