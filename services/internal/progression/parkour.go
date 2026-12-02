package progression

import (
	"context"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	parkourGame = "parkour"
	parkourStat = "best_time_ms"
)

var coursePattern = regexp.MustCompile(`^[a-z0-9_-]{1,32}$`)

// The colon reserves score keys that cannot be written by MatchResult stats.
func parkourKey(course string) string { return parkourStat + ":" + course }

func (b board) isParkour() bool {
	return b.Game == parkourGame && b.Metric == statMetric && strings.HasPrefix(b.Key, parkourKey(""))
}

// RecordParkourTime records a verified lobby finish in each current board period.
func (s *Service) RecordParkourTime(ctx context.Context, req *connect.Request[v1.RecordParkourTimeRequest]) (*connect.Response[v1.RecordParkourTimeResponse], error) {
	who, _ := ctx.Value(callerKey{}).(caller)
	if who.role != "lobby" || who.player == "" {
		return nil, rpcError(connect.CodePermissionDenied, "a current lobby session for the player is required")
	}
	msg := req.Msg
	name := strings.TrimSpace(msg.GetPlayer().GetName())
	if !coursePattern.MatchString(msg.GetCourseId()) || msg.GetElapsedMs() <= 0 || len(name) > 64 ||
		strings.ContainsRune(name, 0) || !utf8.ValidString(name) {
		return nil, invalid("a valid course, positive elapsed time and valid player name are required")
	}
	now := s.now()
	at := msg.GetFinishedAt().AsTime()
	if !msg.GetFinishedAt().IsValid() || at.Before(now.Add(-time.Minute)) || at.After(now.Add(5*time.Second)) {
		return nil, invalid("finished_at must be within one minute of the current time and no more than five seconds ahead")
	}
	err := s.store.write(ctx, func(tx transaction) error {
		p, _, err := load[player](tx, "player", who.player, "")
		if err != nil {
			return err
		}
		if at.Before(p.ResetAt) {
			return nil
		}
		if name != "" && !at.Before(p.NameAt) {
			p.Name, p.NameAt = name, at
		}
		if err := save(tx, "player", who.player, "", p); err != nil {
			return err
		}
		active, err := seasonAt(tx, at)
		if err != nil {
			return err
		}
		periods := boards(at, active.ID, statMetric, parkourGame, parkourKey(msg.CourseId))
		scores := make([]scoreChange, 0, len(periods))
		for _, b := range periods {
			// The existing descending score index puts a faster run first.
			scores = append(scores, scoreChange{Board: b, Player: who.player, Value: -msg.ElapsedMs, At: at, Aggregation: scoreBest})
		}
		return tx.changeScores(scores)
	})
	return respond(&v1.RecordParkourTimeResponse{}, err)
}
