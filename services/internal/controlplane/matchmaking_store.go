package controlplane

import (
	"cmp"
	"context"
	"slices"
	"time"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

type storedTicket struct {
	Game, Mode, Region string
	Players            []*v1.PlayerRef
	Order              int64
	Expires            time.Time
	Assignment         *storedAssignment
}

type storedAssignment struct {
	Event                 *v1.PlayerAssignmentEvent
	Deadline, NextPublish time.Time
	Backoff               time.Duration
}

type seatReservation struct {
	Server   string
	Players  []string
	Deadline time.Time
}

func (s *Service) readMatches(ctx context.Context, run func(*matchmaker)) error {
	return s.store.Read(ctx, func(tx transaction) error {
		m, err := s.loadMatches(tx)
		if err == nil {
			run(m)
		}
		return err
	})
}

func (s *Service) writeMatches(ctx context.Context, run func(transaction, *matchmaker) error) error {
	return s.store.WriteMatches(ctx, func(tx transaction) error {
		return s.updateMatches(tx, run)
	})
}

func (s *Service) updateMatches(tx transaction, run func(transaction, *matchmaker) error) error {
	m, err := s.loadMatches(tx)
	if err != nil {
		return err
	}
	if err := run(tx, m); err != nil {
		return err
	}
	return m.save(tx)
}

func (s *Service) loadMatches(tx transaction) (*matchmaker, error) {
	tickets, err := scan[storedTicket](tx, matchTickets, "")
	if err != nil {
		return nil, err
	}
	reservations, err := scan[seatReservation](tx, matchReservations, "")
	if err != nil {
		return nil, err
	}
	m := newMatchmaker(s.config.TicketTimeout, s.config.ReservationTTL)
	slices.SortFunc(tickets, func(a, b record[storedTicket]) int { return cmp.Compare(a.value.Order, b.value.Order) })
	for _, item := range tickets {
		row := item.value
		t := &ticket{
			id: item.id, order: row.Order, key: queueKey{row.Game, row.Mode, row.Region},
			players: row.Players, expires: row.Expires,
		}
		if assigned := row.Assignment; assigned != nil {
			t.assigned = &ticketAssignment{
				event: assigned.Event, deadline: assigned.Deadline, nextPublish: assigned.NextPublish, backoff: assigned.Backoff,
			}
		}
		m.waiting = append(m.waiting, t)
		for _, player := range t.players {
			m.byPlayer[player.Uuid] = t
		}
		m.lastOrder = row.Order
	}
	now := s.now()
	for _, item := range reservations {
		if item.value.Deadline.After(now) {
			m.addReservation(item.id, item.value)
		} else {
			m.deletedReservations = append(m.deletedReservations, item.id)
		}
	}
	return m, nil
}

func (m *matchmaker) addReservation(id string, seats seatReservation) {
	m.seatClaims[id] = seats
	if m.reservations[seats.Server] == nil {
		m.reservations[seats.Server] = make(map[string]time.Time)
	}
	for _, player := range seats.Players {
		m.reservations[seats.Server][player] = seats.Deadline
	}
}

func (m *matchmaker) removeReservation(id string) {
	seats, found := m.seatClaims[id]
	if !found {
		return
	}
	for _, player := range seats.Players {
		delete(m.reservations[seats.Server], player)
	}
	if len(m.reservations[seats.Server]) == 0 {
		delete(m.reservations, seats.Server)
	}
	delete(m.seatClaims, id)
	delete(m.newReservations, id)
	m.deletedReservations = append(m.deletedReservations, id)
}

func (m *matchmaker) save(tx transaction) error {
	for _, id := range m.deletedTickets {
		if err := tx.remove(matchTickets, id); err != nil {
			return err
		}
	}
	for _, t := range m.waiting {
		if !t.dirty {
			continue
		}
		row := storedTicket{
			Game: t.key.game, Mode: t.key.mode, Region: t.key.region, Order: t.order, Players: t.players, Expires: t.expires,
		}
		if a := t.assigned; a != nil {
			row.Assignment = &storedAssignment{Event: a.event, Deadline: a.deadline, NextPublish: a.nextPublish, Backoff: a.backoff}
		}
		if err := put(tx, matchTickets, t.id, "", row); err != nil {
			return err
		}
	}
	for _, id := range m.deletedReservations {
		if err := tx.remove(matchReservations, id); err != nil {
			return err
		}
	}
	for id, seats := range m.newReservations {
		if err := put(tx, matchReservations, id, "", seats); err != nil {
			return err
		}
	}
	return nil
}
