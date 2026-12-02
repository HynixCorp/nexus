package progression

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"math"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

type player struct {
	Name    string
	NameAt  time.Time
	XP      int64
	Private bool
	ResetAt time.Time
}

type season struct {
	ID, Name   string
	Start, End time.Time
	Tiers      []TierRule
}

func (s season) contains(at time.Time) bool { return !at.Before(s.Start) && at.Before(s.End) }

type assignment struct {
	ID, PreviousID string
	Rule           QuestRule
	Progress       int64
	Rerolled       bool
	RerolledAt     time.Time
	Claimed        bool
}

type questPeriod struct {
	Ends        time.Time
	Assignments []assignment
}

type rank struct {
	Game, Mode, Season string
	Rating, Matches    int32
	LastMatch          time.Time
	DecayedThrough     time.Time
}

type audit struct {
	Fingerprint     string
	Actor           string
	Reason          string
	At              time.Time
	Level           *v1.ProgressionLevel
	BestStatRemoval *bestStatRemoval `json:",omitempty"`
}

type bestStatRemoval struct {
	Board   board
	Removed bool
}

type receipt struct{ Reward Reward }

// Reward is a fixed collection of cosmetic items and virtual currencies.
type Reward struct {
	Coins int64    `json:"coins"`
	Gems  int64    `json:"gems"`
	Items []string `json:"items"`
}

func (r Reward) proto() *v1.ProgressionReward {
	return &v1.ProgressionReward{Coins: r.Coins, Gems: r.Gems, ItemIds: slices.Clone(r.Items)}
}

func stableID(parts ...string) string {
	raw, _ := json.Marshal(parts)
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

func add(value, delta int64) int64 {
	switch {
	case delta > 0 && value > math.MaxInt64-delta:
		return math.MaxInt64
	case delta < 0 && value < math.MinInt64-delta:
		return math.MinInt64
	default:
		return value + delta
	}
}

const (
	daily        = v1.ProgressionPeriod_PROGRESSION_PERIOD_DAILY
	weekly       = v1.ProgressionPeriod_PROGRESSION_PERIOD_WEEKLY
	monthly      = v1.ProgressionPeriod_PROGRESSION_PERIOD_MONTHLY
	seasonal     = v1.ProgressionPeriod_PROGRESSION_PERIOD_SEASON
	allTime      = v1.ProgressionPeriod_PROGRESSION_PERIOD_ALL_TIME
	statMetric   = v1.ProgressionMetric_PROGRESSION_METRIC_STAT
	levelMetric  = v1.ProgressionMetric_PROGRESSION_METRIC_LEVEL
	ratingMetric = v1.ProgressionMetric_PROGRESSION_METRIC_RATING
)

func calendar(period v1.ProgressionPeriod, at time.Time) (string, time.Time) {
	day := time.Date(at.UTC().Year(), at.UTC().Month(), at.UTC().Day(), 0, 0, 0, 0, time.UTC)
	switch period {
	case daily:
		return day.Format(time.DateOnly), day.AddDate(0, 0, 1)
	case weekly:
		monday := day.AddDate(0, 0, -((int(day.Weekday()) + 6) % 7))
		return monday.Format(time.DateOnly), monday.AddDate(0, 0, 7)
	case monthly:
		first := day.AddDate(0, 0, 1-day.Day())
		return first.Format(time.DateOnly), first.AddDate(0, 1, 0)
	default:
		return "", time.Time{}
	}
}

type board struct {
	Period            v1.ProgressionPeriod
	Metric            v1.ProgressionMetric
	Bucket, Game, Key string
}

type score struct {
	Player, Name string
	Value, Rank  int64
}

func boards(at time.Time, seasonID string, metric v1.ProgressionMetric, game, key string) []board {
	result := []board{{Period: allTime, Metric: metric, Game: game, Key: key}}
	if seasonID != "" {
		result = append(result, board{seasonal, metric, seasonID, game, key})
	}
	for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly} {
		bucket, _ := calendar(period, at)
		result = append(result, board{period, metric, bucket, game, key})
	}
	return result
}
