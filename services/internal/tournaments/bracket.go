package tournaments

import (
	"cmp"
	"fmt"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const (
	single     = v1.TournamentFormat_TOURNAMENT_FORMAT_SINGLE_ELIMINATION
	double     = v1.TournamentFormat_TOURNAMENT_FORMAT_DOUBLE_ELIMINATION
	swiss      = v1.TournamentFormat_TOURNAMENT_FORMAT_SWISS
	roundRobin = v1.TournamentFormat_TOURNAMENT_FORMAT_ROUND_ROBIN
	running    = v1.TournamentStatus_TOURNAMENT_STATUS_RUNNING
	complete   = v1.TournamentStatus_TOURNAMENT_STATUS_COMPLETE
	canceled   = v1.TournamentStatus_TOURNAMENT_STATUS_CANCELED
	preparing  = v1.TournamentMatchStatus_TOURNAMENT_MATCH_STATUS_PREPARING
	ready      = v1.TournamentMatchStatus_TOURNAMENT_MATCH_STATUS_READY
	disputed   = v1.TournamentMatchStatus_TOURNAMENT_MATCH_STATUS_DISPUTED
	finished   = v1.TournamentMatchStatus_TOURNAMENT_MATCH_STATUS_COMPLETE
)

type cup struct {
	Tournament     *v1.Tournament `json:",omitempty"`
	Host           string         `json:",omitempty"`
	Creator        string         `json:",omitempty"`
	Funder         string         `json:",omitempty"`
	CreatedAt      int64          `json:",omitempty"`
	ClosedAt       int64          `json:",omitempty"`
	Activity       int64          `json:",omitempty"`
	Community      bool
	Administrators []string     `json:",omitempty"`
	Audit          []auditEntry `json:",omitempty"`
	Round          int32
	Games          map[string]*series
	Outbox         []delivery
}

type series struct {
	Leg                                                     int32
	Server                                                  string
	Requested, Ready, Arrived, ReviewUntil                  time.Time
	DisputedBy, DisputeReason, ResolvedBy, ResolutionReason string
}

type pairing struct{ first, second string }

func (c *cup) entry(id string) *v1.TournamentEntry {
	for _, e := range c.Tournament.Entries {
		if e.Id == id {
			return e
		}
	}
	return nil
}

func (c *cup) match(id string) *v1.TournamentMatch {
	for _, m := range c.Tournament.Matches {
		if m.Id == id {
			return m
		}
	}
	return nil
}

func (c *cup) roster(m *v1.TournamentMatch) (a, b []*v1.PlayerRef) {
	return c.entry(m.FirstEntryId).GetPlayers(), c.entry(m.SecondEntryId).GetPlayers()
}

func (c *cup) member(id string) *v1.TournamentEntry {
	for _, e := range c.Tournament.Entries {
		for _, p := range e.Players {
			if p.Uuid == id {
				return e
			}
		}
	}
	return nil
}

func (c *cup) start(ratings map[string]int32, now time.Time) {
	t := c.Tournament
	t.Status = running
	c.Activity = now.Unix()
	slices.SortStableFunc(t.Entries, func(a, b *v1.TournamentEntry) int {
		return cmp.Compare(seedRating(b, ratings), seedRating(a, ratings))
	})
	var seeded int32
	for _, entry := range t.Entries {
		entry.Dropped = !entry.CheckedIn
		if entry.Dropped {
			continue
		}
		seeded++
		entry.Seed = seeded
	}
	if seeded < 2 {
		t.Status, c.ClosedAt = canceled, now.Unix()
		return
	}
	c.advance(now)
}

func seedRating(e *v1.TournamentEntry, ratings map[string]int32) int64 {
	var sum int64
	for _, p := range e.Players {
		rating, ok := ratings[p.Uuid]
		if !ok {
			rating = 1500
		}
		sum += int64(rating)
	}
	return sum / int64(len(e.Players))
}

func (c *cup) advance(now time.Time) {
	t := c.Tournament
	for t.Status == running {
		var previous []*v1.TournamentMatch
		for _, m := range t.Matches {
			if m.Round != c.Round {
				continue
			}
			if m.Status != finished || c.Games[m.Id].ReviewUntil.After(now) {
				return
			}
			previous = append(previous, m)
		}
		// Apply standings once, after the whole round is settled.
		for _, m := range previous {
			for _, id := range []string{m.FirstEntryId, m.SecondEntryId} {
				e := c.entry(id)
				if e == nil {
					continue
				}
				if id == m.WinnerEntryId {
					e.Wins++
					if m.Resolution == "bye" {
						e.Byes++
					}
				} else {
					e.Losses++
					if m.WinnerEntryId == "" && c.Tournament.Rules.Format == double {
						e.Dropped = true
					}
				}
			}
		}
		pairs, bracket, winner := c.next(previous)
		if len(pairs) == 0 {
			if winner == "" {
				t.Status, c.ClosedAt = canceled, now.Unix()
				return
			}
			t.Status, t.WinnerEntryId, c.ClosedAt = complete, winner, now.Unix()
			for _, p := range c.entry(winner).Players {
				if prize := t.Rules.Prize; prize != nil && (prize.Coins > 0 || len(prize.ItemIds) > 0) {
					c.Outbox = append(c.Outbox, delivery{Kind: "prize", Player: p.Uuid})
				}
			}
			return
		}
		c.Round++
		c.Activity = now.Unix()
		c.Outbox = append(c.Outbox, delivery{Kind: "round", Round: c.Round})
		for i, pair := range pairs {
			id := fmt.Sprintf("%d-%d", c.Round, i+1)
			m := &v1.TournamentMatch{Id: id, Round: c.Round, Bracket: bracket, FirstEntryId: pair.first, SecondEntryId: pair.second, Status: preparing}
			g := &series{Leg: 1, Requested: now}
			if pair.first == "" || pair.second == "" {
				m.Status, m.WinnerEntryId, m.Resolution = finished, cmp.Or(pair.first, pair.second), "bye"
			}
			t.Matches = append(t.Matches, m)
			c.Games[id] = g
		}
	}
}

func (c *cup) next(previous []*v1.TournamentMatch) ([]pairing, string, string) {
	var eligible []string
	for _, e := range c.Tournament.Entries {
		if !e.Dropped {
			eligible = append(eligible, e.Id)
		}
	}
	switch c.Tournament.Rules.Format {
	case single:
		if c.Round == 0 {
			return seededPairs(eligible), "upper", ""
		}
		var survivors []string
		var winner string
		count := 0
		for _, m := range previous {
			id := m.WinnerEntryId
			if id != "" {
				count++
				winner = id
			}
			survivors = append(survivors, id)
		}
		if count <= 1 {
			return nil, "", winner
		}
		return adjacentPairs(survivors), "upper", ""
	case double:
		return c.doublePairs(eligible, previous)
	case swiss:
		ranked := c.standings(eligible)
		if c.Round == c.Tournament.Rules.SwissRounds {
			return nil, "", ranked[0]
		}
		return c.swissPairs(ranked), "swiss", ""
	case roundRobin:
		n := len(eligible) + len(eligible)%2
		if c.Round >= int32(n-1) {
			return nil, "", c.standings(eligible)[0]
		}
		if n != len(eligible) {
			eligible = append(eligible, "")
		}
		for range c.Round {
			last := eligible[n-1]
			copy(eligible[2:], eligible[1:n-1])
			eligible[1] = last
		}
		var pairs []pairing
		for i := range n / 2 {
			if eligible[i] != "" && eligible[n-1-i] != "" {
				pairs = append(pairs, pairing{eligible[i], eligible[n-1-i]})
			}
		}
		return pairs, "round-robin", ""
	default:
		return nil, "", ""
	}
}

func (c *cup) doublePairs(eligible []string, previous []*v1.TournamentMatch) ([]pairing, string, string) {
	var upper, lower []string
	for _, id := range eligible {
		switch c.entry(id).Losses {
		case 0:
			upper = append(upper, id)
		case 1:
			lower = append(lower, id)
		}
	}
	if len(upper)+len(lower) <= 1 {
		return nil, "", cmp.Or(first(upper), first(lower))
	}
	if c.Round == 0 {
		return seededPairs(upper), "upper", ""
	}
	if len(upper) == 1 && len(lower) == 1 {
		return []pairing{{upper[0], lower[0]}}, "final", ""
	}
	if len(upper) == 0 && len(lower) == 2 && len(previous) == 1 && previous[0].Bracket == "final" {
		return []pairing{{previous[0].FirstEntryId, previous[0].SecondEntryId}}, "final-reset", ""
	}
	if len(lower) >= max(2, len(upper)) {
		return c.swissPairs(c.standings(lower)), "lower", ""
	}
	return seededPairs(upper), "upper", ""
}

func first(ids []string) string {
	if len(ids) == 0 {
		return ""
	}
	return ids[0]
}

func seededPairs(ids []string) []pairing {
	n := 1
	order := []int{0}
	for n < len(ids) {
		n *= 2
		next := make([]int, 0, n)
		for _, seed := range order {
			next = append(next, seed, n-1-seed)
		}
		order = next
	}
	seeded := make([]string, n)
	for i, seed := range order {
		if seed < len(ids) {
			seeded[i] = ids[seed]
		}
	}
	return adjacentPairs(seeded)
}

func adjacentPairs(ids []string) []pairing {
	var pairs []pairing
	for i := 0; i < len(ids); i += 2 {
		if ids[i] != "" || ids[i+1] != "" {
			pairs = append(pairs, pairing{ids[i], ids[i+1]})
		} else {
			// Empty bracket positions still affect who advances in single elimination.
			pairs = append(pairs, pairing{})
		}
	}
	return pairs
}

func (c *cup) standings(eligible []string) []string {
	strength := make(map[string]int32)
	for _, m := range c.Tournament.Matches {
		if m.FirstEntryId == "" || m.SecondEntryId == "" {
			continue
		}
		strength[m.FirstEntryId] += c.entry(m.SecondEntryId).Wins
		strength[m.SecondEntryId] += c.entry(m.FirstEntryId).Wins
	}
	ranked := slices.Clone(eligible)
	slices.SortFunc(ranked, func(a, b string) int {
		x, y := c.entry(a), c.entry(b)
		return cmp.Or(cmp.Compare(y.Wins, x.Wins), cmp.Compare(strength[b], strength[a]), cmp.Compare(x.Seed, y.Seed))
	})
	return ranked
}

func (c *cup) swissPairs(ranked []string) []pairing {
	var pairs []pairing
	if len(ranked)%2 != 0 {
		bye := len(ranked) - 1
		for i := bye - 1; i >= 0; i-- {
			if c.entry(ranked[i]).Byes < c.entry(ranked[bye]).Byes {
				bye = i
			}
		}
		pairs = append(pairs, pairing{ranked[bye], ""})
		ranked = slices.Delete(ranked, bye, bye+1)
	}
	seen := make(map[pairing]int)
	for _, m := range c.Tournament.Matches {
		seen[pairing{m.FirstEntryId, m.SecondEntryId}]++
		seen[pairing{m.SecondEntryId, m.FirstEntryId}]++
	}
	budget := 4096
	if matched, ok := freshPairs(ranked, seen, &budget); ok {
		return append(pairs, matched...)
	}
	for len(ranked) > 0 {
		best := 1
		for i := 2; i < len(ranked); i++ {
			if seen[pairing{ranked[0], ranked[i]}] < seen[pairing{ranked[0], ranked[best]}] {
				best = i
			}
		}
		pairs = append(pairs, pairing{ranked[0], ranked[best]})
		ranked = slices.Delete(ranked, best, best+1)[1:]
	}
	return pairs
}

func freshPairs(ids []string, seen map[pairing]int, budget *int) ([]pairing, bool) {
	if len(ids) == 0 {
		return nil, true
	}
	if *budget <= 0 {
		return nil, false
	}
	*budget--
	for i := 1; i < len(ids); i++ {
		pair := pairing{ids[0], ids[i]}
		if seen[pair] != 0 {
			continue
		}
		remaining := slices.Delete(slices.Clone(ids[1:]), i-1, i)
		if tail, ok := freshPairs(remaining, seen, budget); ok {
			return append([]pairing{pair}, tail...), true
		}
	}
	return nil, false
}
