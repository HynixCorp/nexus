package controlplane

import (
	"cmp"
	"context"
	"maps"
	"slices"
	"sync"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
)

const queueSupporterTTL = 5 * time.Second

type supporterAccess struct {
	read  func(context.Context, []string, time.Time) (map[string]*v1.EconomyEntitlements, error)
	mu    sync.Mutex
	cache map[string]cachedSupporter
}

type cachedSupporter struct {
	priorityUntil time.Time
	refreshAt     time.Time
}

// UseSupporterEntitlements wires the in-process economy reader before serving requests.
func (s *Service) UseSupporterEntitlements(read func(context.Context, []string, time.Time) (map[string]*v1.EconomyEntitlements, error)) {
	s.supporters = &supporterAccess{read: read, cache: make(map[string]cachedSupporter)}
}

func (s *Service) extraPrivateSlots(ctx context.Context, tx transaction, owner string) (int64, error) {
	if s.supporters == nil {
		return 0, nil
	}
	if pg, ok := tx.(postgresTx); ok {
		ctx = economy.WithBillingTransaction(ctx, pg.tx)
	}
	grants, err := s.supporters.read(ctx, []string{owner}, s.now())
	return int64(grants[owner].GetSupporter().GetExtraPrivateGameSlots()), err
}

func (s *Service) readQueueOrdering(ctx context.Context, group string, extra []*v1.PlayerRef, now time.Time) (queueOrdering, error) {
	if s.supporters == nil || s.config.PriorityMaxWait == 0 {
		return queueOrdering{}, nil
	}
	var queue []record[storedTicket]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		queue, err = scan[storedTicket](tx, matchTickets, group)
		return err
	}); err != nil {
		return queueOrdering{}, err
	}
	return s.queuePriorities(ctx, queuePlayers(queue, extra, now), now), nil
}

// queuePriorities reads outside the matchmaking transaction. A failed refresh
// falls back to regular FIFO for this decision, including any cache hits.
func (s *Service) queuePriorities(ctx context.Context, ids map[string]bool, now time.Time) queueOrdering {
	wait := s.config.PriorityMaxWait
	if wait >= s.config.TicketTimeout {
		wait = s.config.TicketTimeout / 2
	}
	order := queueOrdering{maxWait: wait, lifetime: s.config.TicketTimeout}
	if s.supporters == nil || len(ids) == 0 || order.maxWait <= 0 {
		return order
	}
	access := s.supporters
	priorities := make(map[string]time.Time)
	var missing []string
	access.mu.Lock()
	for id := range ids {
		entry := access.cache[id]
		if !now.Before(entry.refreshAt) {
			missing = append(missing, id)
		} else if now.Before(entry.priorityUntil) {
			priorities[id] = entry.priorityUntil
		}
	}
	access.mu.Unlock()
	if len(missing) > 0 {
		attempt, cancel := context.WithTimeout(ctx, time.Second)
		grants, err := access.read(attempt, missing, now)
		cancel()
		if err != nil {
			return order
		}
		access.mu.Lock()
		maps.DeleteFunc(access.cache, func(_ string, entry cachedSupporter) bool { return !now.Before(entry.refreshAt) })
		for _, id := range missing {
			entry := cachedSupporter{refreshAt: now.Add(queueSupporterTTL)}
			if grant := grants[id]; grant.GetSupporter().GetQueuePriority() {
				entry.priorityUntil = entry.refreshAt
				if expires := grant.GetSupporterExpiresAt(); expires != nil && expires.AsTime().Before(entry.priorityUntil) {
					entry.priorityUntil = expires.AsTime()
				}
				priorities[id] = entry.priorityUntil
			}
			if previous := access.cache[id]; len(access.cache) < maxQueuedTickets*2 && !previous.refreshAt.After(entry.refreshAt) {
				access.cache[id] = entry
			}
		}
		access.mu.Unlock()
	}
	order.priorityUntil = priorities
	return order
}

type queueOrdering struct {
	maxWait, lifetime time.Duration
	priorityUntil     map[string]time.Time
}

func (o queueOrdering) preferred(players []*v1.PlayerRef, enqueued, expires, now time.Time) bool {
	if enqueued.IsZero() {
		enqueued = expires.Add(-o.lifetime)
	}
	return len(o.priorityUntil) > 0 && (now.Sub(enqueued) >= o.maxWait ||
		slices.ContainsFunc(players, func(p *v1.PlayerRef) bool { return now.Before(o.priorityUntil[p.Uuid]) }))
}

func (o queueOrdering) sort(tickets []*ticket, now time.Time) {
	if len(o.priorityUntil) == 0 {
		return
	}
	// Reorder only the unassigned tickets within each queue. Keep the
	// interleaving of different queues and assignment retries intact.
	type queue struct {
		positions          []int
		preferred, regular []*ticket
	}
	queues := make(map[queueKey]*queue)
	for i, t := range tickets {
		if t.assigned != nil {
			continue
		}
		q := queues[t.key]
		if q == nil {
			q = new(queue)
			queues[t.key] = q
		}
		q.positions = append(q.positions, i)
		if o.preferred(t.players, t.enqueued, t.expires, now) {
			q.preferred = append(q.preferred, t)
		} else {
			q.regular = append(q.regular, t)
		}
	}
	for _, q := range queues {
		for i, t := range q.preferred {
			tickets[q.positions[i]] = t
		}
		for i, t := range q.regular {
			tickets[q.positions[len(q.preferred)+i]] = t
		}
	}
}

func (o queueOrdering) position(active storedTicket, queue []record[storedTicket], now time.Time) int32 {
	if active.Assignment != nil {
		return 0
	}
	preferred := o.preferred(active.Players, active.Enqueued, active.Expires, now)
	position := int32(1)
	for _, item := range queue {
		t := item.value
		if t.Assignment != nil || !t.Expires.After(now) {
			continue
		}
		priority := boolOrder(o.preferred(t.Players, t.Enqueued, t.Expires, now), preferred)
		if cmp.Or(priority, cmp.Compare(t.Order, active.Order)) < 0 {
			position++
		}
	}
	return position
}

func queuePlayers(queue []record[storedTicket], extra []*v1.PlayerRef, now time.Time) map[string]bool {
	ids := make(map[string]bool)
	for _, p := range extra {
		ids[p.Uuid] = true
	}
	for _, row := range queue {
		if row.value.Assignment == nil && row.value.Expires.After(now) {
			for _, p := range row.value.Players {
				ids[p.Uuid] = true
			}
		}
	}
	return ids
}
