package tournaments

import (
	"context"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
)

// auditEntry is stored with the source document and survives cup retention.
type auditEntry struct {
	Action, Actor, Player string
	At                    time.Time
	Match, Reason, Winner string
	Prize                 *v1.TournamentPrize
	Season                *v1.SeasonalEventRules
}

func (s *Service) linked(ctx context.Context, player string) ([]string, error) {
	if player == "" || s.deps.LinkedPlayers == nil {
		return nil, nil
	}
	return s.deps.LinkedPlayers(ctx, player)
}

// conflictingEntries excludes organizers and their linked accounts. It also
// excludes a staff entrant who would compete against a linked entrant.
func (s *Service) conflictingEntries(ctx context.Context, c *cup) (map[string]bool, error) {
	blocked := make(map[string]bool)
	for _, organizer := range append(slices.Clone(c.Administrators), c.Host) {
		if entry := c.member(organizer); entry != nil {
			blocked[entry.Id] = true
		}
		// The creator of an ordinary community cup cannot compete, but the
		// additional linked-account restriction is for staff-run/funded cups.
		if organizer == c.Host && c.Community {
			continue
		}
		linked, err := s.linked(ctx, organizer)
		if err != nil {
			return nil, err
		}
		for _, id := range linked {
			if entry := c.member(id); entry != nil {
				blocked[entry.Id] = true
			}
		}
	}
	if s.deps.Roles == nil || s.deps.LinkedPlayers == nil {
		return blocked, nil
	}
	for _, entry := range c.Tournament.Entries {
		if !entry.CheckedIn || entry.Dropped || blocked[entry.Id] {
			continue
		}
		for _, player := range entry.Players {
			current, err := s.deps.Roles(ctx, player.Uuid)
			if err != nil {
				return nil, err
			}
			if roles.RankOf(current) < roles.Moderator {
				continue
			}
			linked, err := s.linked(ctx, player.Uuid)
			if err != nil {
				return nil, err
			}
			for _, id := range linked {
				if other := c.member(id); other != nil && other.CheckedIn && !other.Dropped && other.Id != entry.Id {
					blocked[entry.Id] = true
					break
				}
			}
		}
	}
	return blocked, nil
}
