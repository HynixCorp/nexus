package progression

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"maps"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

var errInvalidMatch = errors.New("invalid progression match result")

const matchReceiptVersion = 2

type match struct {
	ID, Game, Mode string
	At             time.Time
	Duration       int64
	Participants   map[string]string
	Winners        map[string]bool
	Stats          map[string]map[string]int64
}

type statGroup struct {
	Game, Mode string
	Values     map[string]int64
}

func parseMatch(event *v1.MatchResultEvent) (match, error) {
	r := event.GetResult()
	if r == nil || !labelPattern.MatchString(event.GetServerId()) || !labelPattern.MatchString(r.GetGameType()) ||
		(r.Mode != "" && !labelPattern.MatchString(r.Mode)) || !event.GetAt().IsValid() ||
		len(r.ResultId) > 256 || strings.ContainsRune(r.ResultId, 0) || r.DurationSeconds < 0 ||
		len(r.Participants) > 512 || len(r.Winners) > 512 || len(r.Stats) > 512 {
		return match{}, errInvalidMatch
	}
	m := match{
		ID: stableID(event.ServerId, r.ResultId), Game: r.GameType, Mode: r.Mode, At: event.At.AsTime().Truncate(time.Microsecond), Duration: r.DurationSeconds,
		Participants: make(map[string]string), Winners: make(map[string]bool), Stats: make(map[string]map[string]int64),
	}
	if r.ResultId == "" {
		// Old agents emit deterministic timestamps on retry. Preserve the legacy
		// event digest scheme used by the control plane's stat consumer.
		payload, err := (proto.MarshalOptions{Deterministic: true}).Marshal(event)
		if err != nil {
			return match{}, errInvalidMatch
		}
		hash := sha256.Sum256(payload)
		m.ID = hex.EncodeToString(hash[:])
	}
	for _, ref := range r.Participants {
		id, err := playerID(ref.GetUuid())
		name := strings.TrimSpace(ref.GetName())
		if err != nil || len(name) > 64 || strings.ContainsRune(name, 0) || !utf8.ValidString(name) {
			return match{}, errInvalidMatch
		}
		m.Participants[id] = name
	}
	for _, ref := range r.Winners {
		id, err := playerID(ref.GetUuid())
		_, participated := m.Participants[id]
		if err != nil || !participated {
			return match{}, errInvalidMatch
		}
		m.Winners[id] = true
	}
	for raw, stats := range r.Stats {
		id, err := playerID(raw)
		if err != nil || len(stats.GetDeltas()) > 128 {
			return match{}, errInvalidMatch
		}
		if _, exists := m.Stats[id]; exists {
			return match{}, errInvalidMatch
		}
		deltas := make(map[string]int64, len(stats.GetDeltas()))
		for key, value := range stats.GetDeltas() {
			if statPattern.MatchString(key) && !isStreak(key) {
				deltas[key] = value
			}
		}
		m.Stats[id] = deltas
	}
	return m, nil
}

// Ingest applies one authenticated match event. Eligibility controls XP, quests
// and ranked play. Both eligible and ineligible results accumulate game stats.
func (s *Service) Ingest(ctx context.Context, event *v1.MatchResultEvent, eligible bool) error {
	m, err := parseMatch(event)
	if err != nil {
		return err
	}
	multiplier := int64(1)
	if eligible && s.seasonalXP != nil {
		multiplier, err = s.seasonalXP(ctx, m.Game, m.Mode, m.At)
		if err != nil {
			return err
		}
	}
	return s.store.write(ctx, func(tx transaction) error {
		receipt, err := tx.get(documentKey{Kind: "match", ID: m.ID})
		if err != nil || receipt != nil {
			return err
		}
		active, err := seasonAt(tx, m.At)
		if err != nil {
			return err
		}
		rule := s.config.xpRule(m.Game, m.Mode)
		qualifies := eligible && m.Duration >= rule.MinSeconds && len(m.Participants) >= rule.MinParticipants
		players := make(map[string]player, len(m.Participants)+len(m.Stats))
		for id := range m.Participants {
			players[id] = player{}
		}
		for id := range m.Stats {
			players[id] = player{}
		}
		var scores []scoreChange
		for _, id := range slices.Sorted(maps.Keys(players)) {
			p, _, err := load[player](tx, "player", id, "")
			if err != nil {
				return err
			}
			if !p.ResetAt.IsZero() && !m.At.After(p.ResetAt) {
				delete(players, id)
				continue
			}
			if name := m.Participants[id]; name != "" && !m.At.Before(p.NameAt) {
				p.Name, p.NameAt = name, m.At
			}
			if err := s.filterBestStats(tx, event, m, id); err != nil {
				return err
			}
			scores, err = s.playerMatch(tx, m, active, rule, qualifies, multiplier, id, &p, scores)
			if err != nil {
				return err
			}
			players[id] = p
			if err := save(tx, "player", id, "", p); err != nil {
				return err
			}
		}
		if qualifies && active.ID != "" && isRanked(m.Mode) {
			if event.Result.ReviewParticipantUuid != "" {
				err = holdRating(tx, m, active.ID, event)
			} else {
				scores, err = s.rateMatch(tx, m, active, players, scores)
			}
			if err != nil {
				return err
			}
		}
		if err := changeMatchScores(tx, scores); err != nil {
			return err
		}
		return save(tx, "match", "", m.ID, matchReceiptVersion)
	})
}

func (s *Service) playerMatch(tx transaction, m match, active season, rule XPRule, qualifies bool, multiplier int64,
	id string, p *player, scores []scoreChange,
) ([]scoreChange, error) {
	if _, participated := m.Participants[id]; participated {
		var err error
		scores, err = streakMatch(tx, m, active, id, scores)
		if err != nil {
			return nil, err
		}
	}
	scores, err := s.playerActivityStats(tx, m, active, id, scores)
	if err != nil || len(m.Stats[id]) == 0 {
		return scores, err
	}
	if _, participated := m.Participants[id]; !participated || !qualifies {
		return scores, nil
	}
	return s.playerActivityReward(tx, m, active, rule, multiplier, m.Duration, len(m.Participants), id, p, scores)
}

func (s *Service) playerActivityStats(tx transaction, m match, active season, id string, scores []scoreChange) ([]scoreChange, error) {
	deltas := m.Stats[id]
	if len(deltas) == 0 {
		return scores, nil
	}
	if err := s.accumulate(tx, "stats", id, m.Game+":"+m.Mode, m.Game, m.Mode, deltas); err != nil {
		return nil, err
	}
	if active.ID != "" {
		if err := s.accumulate(tx, "stats:"+active.ID, id, m.Game, m.Game, "", deltas); err != nil {
			return nil, err
		}
	}
	for stat, delta := range deltas {
		if s.config.IsBestStat(m.Game, stat) {
			scores = bestScores(m, active.ID, id, stat, delta, scores)
			continue
		}
		for _, b := range boards(m.At, active.ID, statMetric, m.Game, stat) {
			scores = append(scores, scoreChange{Board: b, Player: id, Value: delta, At: m.At})
		}
	}
	if _, err := s.achievements(tx, id, m.At, true); err != nil {
		return nil, err
	}
	return scores, nil
}

func (s *Service) playerActivityReward(tx transaction, m match, active season, rule XPRule, multiplier, duration int64,
	participants int, id string, p *player, scores []scoreChange,
) ([]scoreChange, error) {
	// A time or other minimum measurement is not additive quest or XP progress.
	if len(s.config.BestStats[m.Game]) != 0 {
		deltas := maps.Clone(m.Stats[id])
		for _, stat := range s.config.BestStats[m.Game] {
			delete(deltas, stat)
		}
		m.Stats = map[string]map[string]int64{id: deltas}
	}
	if err := s.progressQuests(tx, m, id); err != nil {
		return nil, err
	}
	day, _ := calendar(daily, m.At)
	dailyKey := day + ":" + rule.Game + ":" + rule.Mode
	used, _, err := load[int64](tx, "xp-day", id, dailyKey)
	if err != nil {
		return nil, err
	}
	credit := rule.creditSeasonal(duration, participants, m.Stats[id], used, multiplier)
	if credit == 0 {
		return scores, nil
	}
	if err := save(tx, "xp-day", id, dailyKey, add(used, credit)); err != nil {
		return nil, err
	}
	return s.awardXP(tx, id, p, credit, active, m.At, m.ID, scores)
}

func (s *Service) accumulate(tx transaction, kind, player, id, game, mode string, deltas map[string]int64) error {
	group, found, err := load[statGroup](tx, kind, player, id)
	if err != nil {
		return err
	}
	if !found {
		group = statGroup{Game: game, Mode: mode, Values: make(map[string]int64)}
	}
	for key, delta := range deltas {
		if !s.config.IsBestStat(game, key) {
			group.Values[key] = add(group.Values[key], delta)
		} else {
			key = bestValuePrefix + key
			group.Values[key] = lowerPositive(group.Values[key], delta)
		}
	}
	return save(tx, kind, player, id, group)
}

func (s *Service) awardXP(tx transaction, id string, p *player, credit int64, active season, at time.Time,
	source string, scores []scoreChange,
) ([]scoreChange, error) {
	oldLevel := s.config.levelFor(p.XP).Level
	p.XP = add(p.XP, credit)
	level := s.config.levelFor(p.XP)
	if level.Level > oldLevel {
		event := &v1.ProgressionEvent{PlayerUuid: id, Level: level, Kind: v1.ProgressionEventKind_PROGRESSION_EVENT_KIND_LEVEL_UP}
		if err := emit(tx, event, "level", at, source); err != nil {
			return nil, err
		}
		for l, reward := range s.config.LevelRewards {
			if l > oldLevel && l <= level.Level {
				if _, err := queueReward(tx, id, stableID("level", strconv.Itoa(int(l))), "Network level "+strconv.Itoa(int(l)), reward, at); err != nil {
					return nil, err
				}
			}
		}
	}
	if active.ID != "" {
		previous, _, err := load[int64](tx, "pass-xp", id, active.ID)
		if err != nil {
			return nil, err
		}
		next := add(previous, credit)
		if err := save(tx, "pass-xp", id, active.ID, next); err != nil {
			return nil, err
		}
		for i, tier := range active.Tiers {
			if tier.XP > previous && tier.XP <= next {
				event := &v1.ProgressionEvent{PlayerUuid: id, SeasonId: active.ID, BattlePassTier: int32(i + 1),
					Kind: v1.ProgressionEventKind_PROGRESSION_EVENT_KIND_BATTLE_PASS_TIER_REACHED}
				if err := emit(tx, event, "pass", at, source+":"+strconv.Itoa(i)); err != nil {
					return nil, err
				}
			}
		}
	}
	for _, b := range boards(at, active.ID, levelMetric, "", "") {
		scores = append(scores, scoreChange{Board: b, Player: id, Value: credit, At: at})
	}
	return scores, nil
}

func (s *Service) achievements(tx transaction, id string, at time.Time, notify bool) ([]*v1.ProgressionAchievement, error) {
	groups, err := loadAll[statGroup](tx, "stats", id)
	if err != nil {
		return nil, err
	}
	var result []*v1.ProgressionAchievement
	for _, rule := range s.config.Achievements {
		var value int64
		for _, group := range groups {
			if rule.matches(group.Game, group.Mode) && !s.config.IsBestStat(group.Game, rule.Stat) {
				value = add(value, group.Values[rule.Stat])
			}
		}
		var tier int32
		for _, threshold := range rule.Tiers {
			if value < threshold {
				break
			}
			tier++
		}
		best, _, err := load[int32](tx, "achievement", id, rule.ID)
		if err != nil {
			return nil, err
		}
		tier = max(best, tier)
		if tier == 0 {
			continue
		}
		achievement := &v1.ProgressionAchievement{Id: rule.ID, DisplayName: rule.Name, Tier: tier}
		result = append(result, achievement)
		if notify && tier > best {
			if err := save(tx, "achievement", id, rule.ID, tier); err != nil {
				return nil, err
			}
			event := &v1.ProgressionEvent{PlayerUuid: id, Achievement: achievement,
				Kind: v1.ProgressionEventKind_PROGRESSION_EVENT_KIND_ACHIEVEMENT_UNLOCKED}
			if err := emit(tx, event, "achievement", at, stableID(rule.ID, strconv.Itoa(int(tier)), at.Format(time.RFC3339Nano))); err != nil {
				return nil, err
			}
		}
	}
	return result, nil
}
