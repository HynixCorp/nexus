package progression

import (
	"context"
	"encoding/json"
	"maps"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
)

const (
	sessionMinSeconds       = 45
	sessionDailyPlays       = 8
	sessionReceiptRetention = sessionresult.MaxEventAge + 24*time.Hour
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
	if !sessionresult.Recent(m.At, s.now()) {
		return matchresult.ErrInvalid
	}
	for id, p := range event.Players {
		deltas := make(map[string]int64, len(p.GetStats().GetDeltas()))
		for key, value := range p.GetStats().GetDeltas() {
			if event.GameType == "prison" {
				switch key {
				case "games_played":
					continue // Legacy Prison versions reported every join.
				case "active_sessions":
					key = "games_played"
				}
			}
			if value > 0 && statPattern.MatchString(key) && !isStreak(key) && !s.config.IsBestStat(m.Game, key) {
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
		// Check the age again under the same write lock used by pruning.
		if !sessionresult.Recent(m.At, s.now()) {
			return matchresult.ErrInvalid
		}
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
		rule.MinSeconds = max(rule.MinSeconds, sessionMinSeconds)
		day := m.At.UTC().Format(time.DateOnly)
		var scores []scoreChange
		for _, id := range slices.Sorted(maps.Keys(m.Stats)) {
			p, _, err := load[player](tx, "player", id, "")
			if err != nil {
				return err
			}
			if !p.ResetAt.IsZero() && !m.At.After(p.ResetAt) || len(m.Stats[id]) == 0 {
				continue
			}
			seconds := event.Players[id].PresentSeconds
			if m.Stats[id]["games_played"] > 0 {
				delete(m.Stats[id], "games_played")
				if seconds >= rule.MinSeconds {
					plays, _, err := load[int](tx, "session-day", id, day)
					if err != nil {
						return err
					}
					if plays < sessionDailyPlays {
						m.Stats[id]["games_played"] = 1
						if err := save(tx, "session-day", id, day, plays+1); err != nil {
							return err
						}
					}
				}
			}
			if len(m.Stats[id]) == 0 {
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

// RunSessionPrune keeps receipts and daily counters through the replay horizon.
// It runs with the control-plane leader's context.
func (s *Service) RunSessionPrune(ctx context.Context, report func(error)) error {
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := s.pruneSessions(ctx); err != nil && ctx.Err() == nil {
			report(err)
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	return nil
}

func (s *Service) pruneSessions(ctx context.Context) error {
	cutoff := s.now().UTC().Add(-sessionReceiptRetention).Truncate(sessionresult.Window)
	return s.store.write(ctx, func(tx transaction) error { return tx.pruneSessions(cutoff) })
}

func (p postgresTx) pruneSessions(before time.Time) error {
	_, err := p.tx.Exec(p.ctx, `DELETE FROM progression_documents
		WHERE (kind='session' AND (data #>> '{}') COLLATE "C" < $1)
			OR (kind='session-day' AND id < $2)`, before.Format(time.RFC3339), before.Format(time.DateOnly))
	return err
}

func (m *memoryTx) pruneSessions(before time.Time) error {
	day := before.Format(time.DateOnly)
	for key, raw := range m.docs {
		switch key.Kind {
		case "session":
			var at time.Time
			if err := json.Unmarshal(raw, &at); err != nil {
				return err
			}
			if at.Before(before) {
				delete(m.docs, key)
			}
		case "session-day":
			if key.ID < day {
				delete(m.docs, key)
			}
		}
	}
	return nil
}
