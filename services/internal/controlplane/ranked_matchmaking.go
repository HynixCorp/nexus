package controlplane

import (
	"context"
	"maps"
	"slices"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// RankedRatings returns current ratings, including a baseline for unrated players.
type RankedRatings func(context.Context, string, string, []string, time.Time) (map[string]int32, error)

// RankedWindow sets the rating distance allowed as a queue ticket ages.
type RankedWindow struct {
	Initial, Step, Maximum int32
	Every                  time.Duration
}

func (r RankedWindow) at(wait time.Duration) int64 {
	steps := max(0, int64(wait/r.Every))
	return min(int64(r.Maximum), int64(r.Initial)+steps*int64(r.Step))
}

type rankedMatchmaking struct {
	read   RankedRatings
	window RankedWindow
}

// UseRankedMatchmaking enables rating filters for ranked queues before workers start.
func (s *Service) UseRankedMatchmaking(read RankedRatings, window RankedWindow) {
	s.ranked = &rankedMatchmaking{read: read, window: window}
}

func (s *Service) rankedCandidates(ctx context.Context, live []LiveServer, now time.Time) rankedCandidates {
	if s.ranked == nil {
		return rankedCandidates{}
	}
	state := rankedCandidates{config: s.ranked, lifetime: s.config.TicketTimeout, byQueue: make(map[queueKey]map[string]int32)}
	ids := make(map[queueKey]map[string]bool)
	err := s.readMatches(ctx, func(m *matchmaker) {
		for _, t := range m.waiting {
			if !strings.Contains(t.key.mode, "ranked") || !t.expires.After(now) {
				continue
			}
			key := queueKey{game: t.key.game, mode: t.key.mode}
			if ids[key] == nil {
				ids[key] = make(map[string]bool)
			}
			for _, p := range t.players {
				ids[key][p.Uuid] = true
			}
		}
		for key, players := range ids {
			for _, b := range live {
				if !joinable(b) || b.Event.Fleet != key.fleet() {
					continue
				}
				for _, p := range b.Event.Heartbeat.Players {
					players[p.Uuid] = true
				}
				for id, deadline := range m.reservations[b.Event.ServerId] {
					if deadline.After(now) {
						players[id] = true
					}
				}
			}
		}
	})
	if err != nil {
		s.log.WarnContext(ctx, "ranked queue snapshot will retry", "error", err)
		return state
	}
	attempt, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	for key, players := range ids {
		values, err := s.ranked.read(attempt, key.game, key.mode, slices.Sorted(maps.Keys(players)), now)
		if err != nil {
			s.log.WarnContext(ctx, "ranked ratings will retry", "game", key.game, "mode", key.mode, "error", err)
			continue
		}
		state.byQueue[key] = values
	}
	return state
}

type rankedCandidates struct {
	config   *rankedMatchmaking
	lifetime time.Duration
	byQueue  map[queueKey]map[string]int32
}

func (r rankedCandidates) enabled(t *ticket) bool {
	return r.config != nil && strings.Contains(t.key.mode, "ranked")
}

func (r rankedCandidates) filter(m *matchmaker, t *ticket, live []LiveServer, now time.Time) []LiveServer {
	if !r.enabled(t) {
		return live
	}
	key := queueKey{game: t.key.game, mode: t.key.mode}
	ratings := r.byQueue[key]
	rating, found := rosterRating(t.players, ratings)
	if !found {
		return nil
	}
	window := r.config.window.at(r.lifetime - t.expires.Sub(now))
	var occupied, empty []LiveServer
	for _, b := range live {
		if !joinable(b) || b.Event.Fleet != key.fleet() || b.Event.GameType != key.game {
			continue
		}
		heartbeat := b.Event.Heartbeat
		reserved := m.reservations[b.Event.ServerId]
		if int(heartbeat.OpenSlots)-pendingSeats(heartbeat.Players, reserved) < len(t.players) ||
			partyAlreadyPresent(heartbeat.Players, t.players, reserved) {
			continue
		}
		if len(heartbeat.Players)+len(reserved) == 0 {
			empty = append(empty, b)
			continue
		}
		if fitsRankedServer(ratings, rating, window, heartbeat.Players, reserved) {
			occupied = append(occupied, b)
		}
	}
	// Finish filling a compatible arena before opening a second one, even if
	// the second arena is in the incoming ticket's preferred region.
	if len(occupied) != 0 {
		return occupied
	}
	// Empty arenas with the same open capacity have identical opponent tests.
	// Check the waiting roster once per capacity, even when a fleet is large.
	opponentBySlots := make(map[int]bool)
	return slices.DeleteFunc(empty, func(b LiveServer) bool {
		slots := int(b.Event.Heartbeat.OpenSlots)
		fits, checked := opponentBySlots[slots]
		if !checked {
			fits = r.hasOpponent(m, t, ratings, rating, window, slots, now)
			opponentBySlots[slots] = fits
		}
		return !fits
	})
}

func (r rankedCandidates) needsCapacity(m *matchmaker, t *ticket, live []LiveServer, capacity int, now time.Time) bool {
	candidates := r.filter(m, t, live, now)
	if !r.enabled(t) {
		return selectServer(t.key, t.players, candidates, m.reservations) == nil
	}
	if len(candidates) > 0 {
		return false
	}
	ratings := r.byQueue[queueKey{game: t.key.game, mode: t.key.mode}]
	rating, found := rosterRating(t.players, ratings)
	window := r.config.window.at(r.lifetime - t.expires.Sub(now))
	return found && r.hasOpponent(m, t, ratings, rating, window, capacity, now)
}

func (r rankedCandidates) hasOpponent(m *matchmaker, t *ticket, ratings map[string]int32, rating, window int64, slots int, now time.Time) bool {
	for _, other := range m.waiting {
		if other == t || other.assigned != nil || other.key.game != t.key.game || other.key.mode != t.key.mode ||
			!other.expires.After(now) || len(t.players)+len(other.players) > slots ||
			(t.key.game == "duels" && len(t.players) != len(other.players)) {
			continue
		}
		opponentRating, found := rosterRating(other.players, ratings)
		if !found {
			continue
		}
		otherWindow := r.config.window.at(r.lifetime - other.expires.Sub(now))
		if fitsRankedServer(ratings, rating, window, other.players, nil) &&
			fitsRankedServer(ratings, opponentRating, otherWindow, t.players, nil) {
			return true
		}
	}
	return false
}

func fitsRankedServer(ratings map[string]int32, rating, window int64, players []*v1.PlayerRef, reserved map[string]time.Time) bool {
	fits := func(id string) bool {
		other, found := ratings[id]
		diff := int64(other) - rating
		return found && -window <= diff && diff <= window
	}
	for _, p := range players {
		if !fits(p.Uuid) {
			return false
		}
	}
	for id := range reserved {
		if !fits(id) {
			return false
		}
	}
	return true
}

func rosterRating(players []*v1.PlayerRef, ratings map[string]int32) (int64, bool) {
	var sum int64
	for _, p := range players {
		value, found := ratings[p.Uuid]
		if !found {
			return 0, false
		}
		sum += int64(value)
	}
	return sum / int64(len(players)), true
}
