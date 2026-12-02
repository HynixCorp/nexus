package tournaments

import (
	"context"
	"time"
)

func (c cup) lastActivity() time.Time {
	return time.Unix(max(c.Activity, c.Tournament.Rules.StartsAt.GetSeconds()), 0)
}

func (s *Service) abandonCup(ctx context.Context, key string, now time.Time) error {
	return edit(ctx, s.db, key, func(c *cup, found bool) error {
		if !found || c.Tournament == nil || c.terminal() || now.Before(c.lastActivity().Add(s.config.CupInactivity)) {
			return errSkipDocument
		}
		c.Tournament.Status, c.ClosedAt = canceled, now.Unix()
		for _, g := range c.Games {
			c.retire(g)
		}
		return nil
	})
}

func (s *Service) archiveCups(ctx context.Context, now time.Time) error {
	before := now.Add(-s.config.CupRetention)
	keys, err := s.db.cupRetention(ctx, before, 4*pageSize)
	if err != nil {
		return err
	}
	for _, key := range keys {
		if err := edit(ctx, s.db, key, func(c *cup, found bool) error {
			if !found || c.Tournament == nil || !c.terminal() || len(c.Outbox) != 0 {
				return errSkipDocument
			}
			closedAt := c.ClosedAt
			if closedAt == 0 {
				closedAt = c.Tournament.Rules.StartsAt.GetSeconds()
			}
			if closedAt > before.Unix() {
				return errSkipDocument
			}
			// Keep the ID and audit trail without retaining participant or
			// arena state. An old grant or arena ID cannot then be reused.
			*c = cup{Creator: c.Creator, Host: c.Host, Funder: c.Funder, CreatedAt: c.CreatedAt, Audit: c.Audit}
			return nil
		}); err != nil {
			return err
		}
	}
	return nil
}
