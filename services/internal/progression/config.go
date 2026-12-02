package progression

import (
	"bytes"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"regexp"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

var (
	labelPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_.-]{0,63}$`)
	statPattern  = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)
)

//go:embed defaults.json
var defaultConfig []byte

// XPRule controls eligibility and credits for a game, with an optional specific mode.
type XPRule struct {
	Game            string           `json:"game"`
	Mode            string           `json:"mode"`
	MinSeconds      int64            `json:"minSeconds"`
	MinParticipants int              `json:"minParticipants"`
	PerStat         map[string]int64 `json:"perStat"`
	DailySoftCap    int64            `json:"dailySoftCap"`
	AfterCapPercent int64            `json:"afterCapPercent"`
}

// Goal filters match counters by game, mode and stat key. Empty game or mode matches any.
type Goal struct {
	Game string `json:"game"`
	Mode string `json:"mode"`
	Stat string `json:"stat"`
}

func (g Goal) matches(game, mode string) bool {
	return (g.Game == "" || g.Game == game) && (g.Mode == "" || g.Mode == mode)
}

// QuestRule defines an assignment candidate in a daily or weekly pool.
type QuestRule struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	Period string `json:"period"`
	Goal
	Target int64  `json:"target"`
	Reward Reward `json:"reward"`
}

// AchievementRule specifies ascending thresholds for a lifetime goal.
type AchievementRule struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Goal
	Tiers []int64 `json:"tiers"`
}

// TierRule contains cumulative season XP requirements and fixed reward contents.
type TierRule struct {
	XP      int64  `json:"xp"`
	Free    Reward `json:"free"`
	Premium Reward `json:"premium"`
}

// Division is a name and minimum rating, sorted from lowest to highest.
type Division struct {
	Name string `json:"name"`
	Min  int32  `json:"min"`
}

// RankedRule configures the Elo variant and inactivity decay.
type RankedRule struct {
	Base               int32      `json:"base"`
	K                  int32      `json:"k"`
	PlacementK         int32      `json:"placementK"`
	PairingsPerDay     int        `json:"pairingsPerDay"`
	Placements         int32      `json:"placements"`
	DecayGraceDays     int        `json:"decayGraceDays"`
	DecayEveryDays     int        `json:"decayEveryDays"`
	DecayPoints        int32      `json:"decayPoints"`
	WindowInitial      int32      `json:"windowInitial"`
	WindowStep         int32      `json:"windowStep"`
	WindowMaximum      int32      `json:"windowMaximum"`
	WindowEverySeconds int        `json:"windowEverySeconds"`
	Divisions          []Division `json:"divisions"`
}

// Config defines progression rules and the starter season.
type Config struct {
	InitialSeasonDays int                 `json:"initialSeasonDays"`
	DefaultXP         XPRule              `json:"defaultXp"`
	XP                []XPRule            `json:"xp"`
	LevelBaseXP       int64               `json:"levelBaseXp"`
	LevelStepXP       int64               `json:"levelStepXp"`
	MaxLevel          int32               `json:"maxLevel"`
	LevelRewards      map[int32]Reward    `json:"levelRewards"`
	Quests            []QuestRule         `json:"quests"`
	Achievements      []AchievementRule   `json:"achievements"`
	Pass              []TierRule          `json:"pass"`
	Ranked            RankedRule          `json:"ranked"`
	BestStats         map[string][]string `json:"bestStats"`
	BestStatMinimums  []BestStatMinimum   `json:"bestStatMinimums"`
}

// BestStatMinimum sets the smallest plausible measurement for a declared stat.
// An empty mode supplies the fallback for modes without their own minimum.
type BestStatMinimum struct {
	Game    string `json:"game"`
	Stat    string `json:"stat"`
	Mode    string `json:"mode"`
	Minimum int64  `json:"minimum"`
}

// LoadConfig overlays a JSON configuration document on the bundled defaults.
// JSON is used so Helm can pass its native values as one environment variable.
func LoadConfig(raw string) (Config, error) {
	var cfg Config
	if err := json.Unmarshal(defaultConfig, &cfg); err != nil {
		return cfg, err
	}
	if raw != "" {
		// Decode an explicit replacement list from zero values. A reused slice
		// would inherit fields (for example a mode) from the bundled rules.
		bundledMinimums := cfg.BestStatMinimums
		cfg.BestStatMinimums = nil
		decoder := json.NewDecoder(bytes.NewBufferString(raw))
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&cfg); err != nil {
			return cfg, err
		}
		if err := decoder.Decode(new(any)); err != io.EOF {
			return cfg, errors.New("expected a single progression configuration object")
		}
		if cfg.BestStatMinimums == nil {
			for _, rule := range bundledMinimums {
				if cfg.IsBestStat(rule.Game, rule.Stat) {
					cfg.BestStatMinimums = append(cfg.BestStatMinimums, rule)
				}
			}
		}
	}
	return cfg, cfg.validate()
}

func (cfg Config) validate() error {
	if cfg.InitialSeasonDays < 1 || cfg.InitialSeasonDays > 3660 || cfg.MaxLevel < 2 || cfg.MaxLevel > 10000 ||
		cfg.LevelBaseXP <= 0 || cfg.LevelBaseXP > 1e9 || cfg.LevelStepXP < 0 || cfg.LevelStepXP > 1e9 {
		return errors.New("invalid progression season or level curve")
	}
	if cfg.DefaultXP.Game != "" || cfg.DefaultXP.Mode != "" || !validXP(cfg.DefaultXP) {
		return errors.New("invalid default XP rule")
	}
	queues := map[string]bool{}
	for _, rule := range cfg.XP {
		key := rule.Game + ":" + rule.Mode
		if !labelPattern.MatchString(rule.Game) || queues[key] || !validXP(rule) {
			return fmt.Errorf("invalid or duplicate XP rule for %s", key)
		}
		queues[key] = true
	}
	for game, stats := range cfg.BestStats {
		if !labelPattern.MatchString(game) {
			return fmt.Errorf("invalid game %q in bestStats", game)
		}
		keys := map[string]bool{}
		for _, stat := range stats {
			if !statPattern.MatchString(stat) || keys[stat] || isStreak(stat) || game == parkourGame && stat == parkourStat {
				return fmt.Errorf("invalid or duplicate best stat %q for %s", stat, game)
			}
			keys[stat] = true
		}
	}
	minimums := map[string]bool{}
	for _, rule := range cfg.BestStatMinimums {
		key := rule.Game + ":" + rule.Stat + ":" + rule.Mode
		if !cfg.IsBestStat(rule.Game, rule.Stat) || rule.Minimum < 1 || minimums[key] ||
			(rule.Mode != "" && !labelPattern.MatchString(rule.Mode)) {
			return fmt.Errorf("invalid or duplicate best stat minimum for %s", key)
		}
		minimums[key] = true
	}
	for level, reward := range cfg.LevelRewards {
		if level < 2 || level > cfg.MaxLevel || !validReward(reward) {
			return fmt.Errorf("invalid reward for level %d", level)
		}
	}
	ids := map[string]bool{}
	for _, q := range cfg.Quests {
		if !labelPattern.MatchString(q.ID) || ids[q.ID] || q.Name == "" || !validGoal(q.Goal) ||
			(q.Period != "daily" && q.Period != "weekly") || q.Target <= 0 || !validReward(q.Reward) {
			return fmt.Errorf("invalid or duplicate quest %q", q.ID)
		}
		ids[q.ID] = true
	}
	clear(ids)
	for _, a := range cfg.Achievements {
		if !labelPattern.MatchString(a.ID) || ids[a.ID] || a.Name == "" || !validGoal(a.Goal) || len(a.Tiers) == 0 {
			return fmt.Errorf("invalid or duplicate achievement %q", a.ID)
		}
		var previous int64
		for _, tier := range a.Tiers {
			if tier <= previous {
				return fmt.Errorf("achievement %q tiers must increase", a.ID)
			}
			previous = tier
		}
		ids[a.ID] = true
	}
	var previous int64
	for _, tier := range cfg.Pass {
		if tier.XP <= previous || !validReward(tier.Free) || !validReward(tier.Premium) {
			return errors.New("battle-pass requirements must increase and rewards must be valid")
		}
		previous = tier.XP
	}
	r := cfg.Ranked
	if r.Base < 0 || r.Base > 5000 || r.K < 1 || r.K > 200 || r.PlacementK < 1 || r.PlacementK > 200 ||
		r.Placements < 1 || r.PairingsPerDay < 1 || r.PairingsPerDay > 100 || r.DecayGraceDays < 0 || r.DecayGraceDays > 3660 || r.DecayEveryDays < 1 ||
		r.DecayEveryDays > 3660 || r.DecayPoints < 0 || r.DecayPoints > 5000 || len(r.Divisions) == 0 ||
		r.WindowInitial < 0 || r.WindowStep <= 0 || r.WindowStep > 5000 || r.WindowMaximum < r.WindowInitial ||
		r.WindowMaximum > 5000 || r.WindowEverySeconds < 1 || r.WindowEverySeconds > 3600 {
		return errors.New("invalid ranked settings")
	}
	var last int32 = -1
	for _, d := range r.Divisions {
		if d.Name == "" || d.Min <= last || d.Min > 5000 {
			return errors.New("invalid ranked division thresholds")
		}
		last = d.Min
	}
	return nil
}

func validXP(r XPRule) bool {
	if (r.Mode != "" && !labelPattern.MatchString(r.Mode)) || r.MinSeconds < 0 || r.MinParticipants < 2 ||
		r.MinParticipants > 512 || r.DailySoftCap < 0 || r.AfterCapPercent < 0 || r.AfterCapPercent > 100 {
		return false
	}
	for key, xp := range r.PerStat {
		if !statPattern.MatchString(key) || xp < 0 || xp > 1e6 {
			return false
		}
	}
	return true
}

func validGoal(g Goal) bool {
	return statPattern.MatchString(g.Stat) && (g.Game == "" || labelPattern.MatchString(g.Game)) &&
		(g.Mode == "" || labelPattern.MatchString(g.Mode))
}

func validReward(r Reward) bool {
	if r.Gems < 0 || r.Coins < 0 || r.Gems > 1e9 || r.Coins > 1e9 || len(r.Items) > 32 {
		return false
	}
	for _, id := range r.Items {
		if !labelPattern.MatchString(id) {
			return false
		}
	}
	return true
}

// IsBestStat reports whether a stat is a minimum measurement instead of an additive counter.
func (cfg Config) IsBestStat(game, stat string) bool {
	return slices.Contains(cfg.BestStats[game], stat)
}

func (cfg Config) bestStatMinimum(game, stat, mode string) int64 {
	minimum := int64(1)
	for _, rule := range cfg.BestStatMinimums {
		if rule.Game == game && rule.Stat == stat {
			if rule.Mode == mode {
				return rule.Minimum
			}
			if rule.Mode == "" {
				minimum = rule.Minimum
			}
		}
	}
	return minimum
}

func (cfg Config) xpRule(game, mode string) XPRule {
	selected := cfg.DefaultXP
	for _, rule := range cfg.XP {
		if rule.Game == game {
			if rule.Mode != "" && rule.Mode == mode {
				return rule
			}
			if rule.Mode == "" {
				selected = rule
			}
		}
	}
	return selected
}

func (cfg Config) levelFor(xp int64) *v1.ProgressionLevel {
	var remaining = xp
	for level := int32(1); level < cfg.MaxLevel; level++ {
		step := cfg.LevelBaseXP + int64(level-1)*cfg.LevelStepXP
		if remaining < step {
			return &v1.ProgressionLevel{Level: level, TotalXp: xp, LevelXp: remaining, NextLevelXp: step}
		}
		remaining -= step
	}
	return &v1.ProgressionLevel{Level: cfg.MaxLevel, TotalXp: xp, LevelXp: remaining}
}

func (r XPRule) credit(duration int64, participants int, deltas map[string]int64, used int64) int64 {
	return r.creditSeasonal(duration, participants, deltas, used, 1)
}

func (r XPRule) creditSeasonal(duration int64, participants int, deltas map[string]int64, used, multiplier int64) int64 {
	if duration < r.MinSeconds || participants < r.MinParticipants {
		return 0
	}
	var gross int64
	for key, rate := range r.PerStat {
		if rate > 0 && deltas[key] > 0 {
			gross = add(gross, min(math.MaxInt64/rate, deltas[key])*rate)
		}
	}
	multiplier = min(4, max(1, multiplier))
	gross = min(math.MaxInt64/multiplier, gross) * multiplier
	full := min(gross, max(0, r.DailySoftCap-used))
	excess := gross - full
	return full + excess/100*r.AfterCapPercent + excess%100*r.AfterCapPercent/100
}

func (r RankedRule) decay(state rank, at time.Time) rank {
	if state.Matches < r.Placements || state.Rating <= r.Base || r.DecayPoints == 0 {
		return state
	}
	from := state.LastMatch.AddDate(0, 0, r.DecayGraceDays)
	if state.DecayedThrough.After(from) {
		from = state.DecayedThrough
	}
	period := time.Duration(r.DecayEveryDays) * 24 * time.Hour
	steps := int64(at.Sub(from) / period)
	if steps > 0 {
		state.Rating = int32(max(int64(r.Base), int64(state.Rating)-steps*int64(r.DecayPoints)))
		state.DecayedThrough = from.Add(time.Duration(steps) * period)
	}
	return state
}
