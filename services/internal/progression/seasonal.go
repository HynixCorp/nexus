package progression

import (
	"context"
	"time"
)

// UseSeasonalXP installs a multiplier evaluated at the verified match end.
// The ingestion rule still enforces minimum duration, participants and daily
// soft caps. Configure this before starting the consumer.
func (s *Service) UseSeasonalXP(read func(context.Context, string, string, time.Time) (int64, error)) {
	s.seasonalXP = read
}
