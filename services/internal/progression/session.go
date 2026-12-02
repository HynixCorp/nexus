package progression

import (
	"context"
	"maps"
	"slices"
	"strings"
	"unicode/utf8"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
)

// IngestSession applies accepted session stats to the same boards and stat
// goals as matches. Players qualify for rewards on their own observed duration.
func (s *Service) IngestSession(ctx context.Context, event *v1.VerifiedSessionResult) error {
	if !sessionresult.Validate(event) {
		return matchresult.ErrInvalid
	}
	m := match{
		ID: "session:" + sessionresult.ID(event), Game: event.GameType, Mode: event.Mode,
		At:    event.WindowStart.AsTime().Add(sessionresult.Window),
		Stats: make(map[string]map[string]int64, len(event.Players)),
	}
	for id, p := range event.Players {
		deltas := make(map[string]int64, len(p.GetStats().GetDeltas()))
		for key, value := range p.GetStats().GetDeltas() {
			if statPattern.MatchString(key) && !isStreak(key) {
				deltas[key] = value
			}
		}
		m.Stats[id] = deltas
	}
	multiplier := int64(1)
	if s.seasonalXP != nil {
		var err error
		multiplier, err = s.seasonalXP(ctx, m.Game, m.Mode, m.At)
		if err != nil {
			return err
		}
	}
	return s.store.write(ctx, func(tx transaction) error {
		receipt, err := tx.get(documentKey{Kind: "session", ID: m.ID})
		if err != nil || receipt != nil {
			return err
		}
		active, err := seasonAt(tx, m.At)
		if err != nil {
			return err
		}
		rule := s.config.xpRule(m.Game, m.Mode)
		// Session eligibility is per player, independent of backend capacity.
		rule.MinParticipants = 1
		var scores []scoreChange
		for _, id := range slices.Sorted(maps.Keys(m.Stats)) {
			p, _, err := load[player](tx, "player", id, "")
			if err != nil {
				return err
			}
			if !p.ResetAt.IsZero() && !m.At.After(p.ResetAt) || len(m.Stats[id]) == 0 {
				continue
			}
			name := event.Players[id].PlayerName
			if name != "" && len(name) <= 64 && utf8.ValidString(name) && !strings.ContainsRune(name, 0) && !m.At.Before(p.NameAt) {
				p.Name, p.NameAt = name, m.At
			}
			scores, err = s.playerActivityStats(tx, m, active, id, scores)
			if err != nil {
				return err
			}
			seconds := event.Players[id].PresentSeconds
			if seconds >= rule.MinSeconds {
				scores, err = s.playerActivityReward(tx, m, active, rule, multiplier, seconds, 1, id, &p, scores)
				if err != nil {
					return err
				}
			}
			if err := save(tx, "player", id, "", p); err != nil {
				return err
			}
		}
		if err := changeMatchScores(tx, scores); err != nil {
			return err
		}
		return save(tx, "session", "", m.ID, m.At)
	})
}
