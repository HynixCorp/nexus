package controlplane

import (
	"cmp"
	"context"
	"encoding/json"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
)

const maxQueuedTickets = 10000

type storedTicket struct {
	Game, Mode, Region string
	Players            []*v1.PlayerRef
	Order              int64
	Enqueued, Expires  time.Time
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
	m := newMatchmaker(s.config.ReservationTTL)
	slices.SortFunc(tickets, func(a, b record[storedTicket]) int {
		return cmp.Or(cmp.Compare(a.value.Order, b.value.Order), cmp.Compare(a.id, b.id))
	})
	for _, item := range tickets {
		row := item.value
		t := &ticket{
			id: item.id, order: row.Order, key: queueKey{row.Game, row.Mode, row.Region},
			players: row.Players, enqueued: row.Enqueued, expires: row.Expires,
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
		if err := tx.removeMatchTicket(id); err != nil {
			return err
		}
	}
	for _, t := range m.waiting {
		if !t.dirty {
			continue
		}
		row := storedTicket{
			Game: t.key.game, Mode: t.key.mode, Region: t.key.region, Order: t.order, Players: t.players, Enqueued: t.enqueued, Expires: t.expires,
		}
		if a := t.assigned; a != nil {
			row.Assignment = &storedAssignment{Event: a.event, Deadline: a.deadline, NextPublish: a.nextPublish, Backoff: a.backoff}
		}
		if err := put(tx, matchTickets, t.id, t.key.storeKey(), row); err != nil {
			return err
		}
	}
	for _, id := range m.deletedReservations {
		if err := tx.remove(matchReservations, id); err != nil {
			return err
		}
	}
	for id, seats := range m.newReservations {
		if err := put(tx, matchReservations, id, seats.Server, seats); err != nil {
			return err
		}
	}
	return nil
}

func (key queueKey) storeKey() string { return key.game + ":" + key.mode + ":" + key.region }

func (t storedTicket) alive(now time.Time) bool {
	return t.Expires.After(now) || t.Assignment != nil && t.Assignment.Deadline.After(now)
}

func matchTicketFor(tx transaction, player string) (record[storedTicket], error) {
	index, found, err := tx.get(matchPlayers, player)
	if err != nil || !found {
		return record[storedTicket]{}, err
	}
	ticket, _, err := get[storedTicket](tx, matchTickets, index.group)
	return record[storedTicket]{id: index.group, value: ticket}, err
}

func dequeueMatchTicket(tx transaction, player string, now time.Time) (bool, error) {
	active, err := matchTicketFor(tx, player)
	if err != nil || active.id == "" {
		return true, err
	}
	if active.value.Assignment != nil && active.value.alive(now) {
		return false, nil
	}
	return true, tx.removeMatchTicket(active.id)
}

func enqueueMatchTicket(tx transaction, key queueKey, players []*v1.PlayerRef, now time.Time, lifetime time.Duration, priorities queueOrdering) (string, int32, error) {
	for _, player := range players {
		current, err := matchTicketFor(tx, player.Uuid)
		if err != nil {
			return "", 0, err
		}
		if current.id == "" {
			continue
		}
		if !current.value.alive(now) {
			if err := tx.removeMatchTicket(current.id); err != nil {
				return "", 0, err
			}
			continue
		}
		t := current.value
		same := t.Game == key.game && t.Mode == key.mode && t.Region == key.region &&
			slices.EqualFunc(t.Players, players, func(a, b *v1.PlayerRef) bool { return a.Uuid == b.Uuid })
		if !same {
			return "", 0, rpcError(connect.CodeAlreadyExists, "a player already has an active ticket")
		}
		position, err := matchPosition(tx, t, now, priorities)
		return current.id, position, err
	}
	count, err := tx.matchTicketCount()
	if err != nil {
		return "", 0, err
	}
	if count >= maxQueuedTickets {
		return "", 0, rpcError(connect.CodeResourceExhausted, "matchmaking is at capacity")
	}
	order, err := tx.nextMatchOrder()
	if err != nil {
		return "", 0, err
	}
	t := storedTicket{Game: key.game, Mode: key.mode, Region: key.region, Order: order, Players: players, Enqueued: now, Expires: now.Add(lifetime)}
	id := uuid.NewString()
	if err := tx.insertMatchTicket(id, t); err != nil {
		return "", 0, err
	}
	position, err := matchPosition(tx, t, now, priorities)
	return id, position, err
}

func matchPosition(tx transaction, ticket storedTicket, now time.Time, priorities queueOrdering) (int32, error) {
	if ticket.Assignment != nil {
		return 0, nil
	}
	key := queueKey{ticket.Game, ticket.Mode, ticket.Region}
	if len(priorities.priorityUntil) > 0 {
		queue, err := scan[storedTicket](tx, matchTickets, key.storeKey())
		return priorities.position(ticket, queue, now), err
	}
	before, err := tx.waitingBefore(key.storeKey(), ticket.Order, now)
	return before + 1, err
}

func enqueueCapacity(tx transaction, key queueKey, roster []*v1.PlayerRef, live []LiveServer, now time.Time) (bool, error) {
	var ids []string
	for _, server := range live {
		if joinable(server) && server.Event.Fleet == key.fleet() && server.Event.GameType == key.game {
			ids = append(ids, server.Event.ServerId)
		}
	}
	if len(ids) == 0 {
		return false, nil
	}
	rows, err := scanGrouped[seatReservation](tx, matchReservations, ids)
	if err != nil {
		return false, err
	}
	m := newMatchmaker(0)
	for _, reservations := range rows {
		for _, reservation := range reservations {
			if reservation.value.Deadline.After(now) {
				m.addReservation(reservation.id, reservation.value)
			}
		}
	}
	return selectServer(key, roster, live, m.reservations) != nil, nil
}

func (s postgresTx) matchTicketCount() (int, error) {
	var count int
	err := s.tx.QueryRow(s.ctx, `SELECT ticket_count FROM matchmaking_lock WHERE id=1`).Scan(&count)
	return count, err
}

func (s postgresTx) nextMatchOrder() (int64, error) {
	var order int64
	err := s.tx.QueryRow(s.ctx, `UPDATE matchmaking_lock SET last_order=last_order+1 WHERE id=1 RETURNING last_order`).Scan(&order)
	return order, err
}

func (s postgresTx) insertMatchTicket(id string, ticket storedTicket) error {
	key := queueKey{ticket.Game, ticket.Mode, ticket.Region}
	return put(s, matchTickets, id, key.storeKey(), ticket)
}

func (s postgresTx) removeMatchTicket(id string) error { return s.remove(matchTickets, id) }

func (s postgresTx) waitingBefore(queue string, order int64, now time.Time) (int32, error) {
	var count int32
	err := s.tx.QueryRow(s.ctx, `SELECT count(*) FROM matchmaking_tickets
		WHERE group_id=$1 AND (document->>'Order')::bigint < $2
			AND document->>'Assignment' IS NULL AND (document->>'Expires')::timestamptz > $3`,
		queue, order, now).Scan(&count)
	return count, err
}

// memoryMatchRows keeps mutable indexes behind memoryStore's transaction lock.
// Writes stage only the touched rows so a rollback needs no whole-table copy.
type memoryMatchRows struct {
	byID    map[table]map[string]row
	byGroup map[table]map[string]map[string]row
	order   int64
}

func matchTable(name table) bool {
	return name == matchTickets || name == matchPlayers || name == matchReservations
}

func (s memoryTx) getMatchRow(name table, id string) (row, bool) {
	if r, found := s.matchChanges[name][id]; found {
		return r, r.data != nil
	}
	r, found := s.matches.byID[name][id]
	return r, found
}

func (s memoryTx) scanMatchRows(name table, group string) []row {
	base := s.matches.byID[name]
	if group != "" {
		base = s.matches.byGroup[name][group]
	}
	changes := s.matchChanges[name]
	rows := make([]row, 0, len(base))
	for id, r := range base {
		if _, changed := changes[id]; !changed {
			rows = append(rows, r)
		}
	}
	for _, r := range changes {
		if r.data != nil && (group == "" || r.group == group) {
			rows = append(rows, r)
		}
	}
	return rows
}

func (s memoryTx) stageMatchRow(name table, r row) {
	if s.matchChanges[name] == nil {
		s.matchChanges[name] = make(map[string]row)
	}
	s.matchChanges[name][r.id] = r
}

func (s *memoryMatchRows) apply(changes map[table]map[string]row) {
	for name, updates := range changes {
		byID, byGroup := s.byID[name], s.byGroup[name]
		if byID == nil {
			byID, byGroup = make(map[string]row), make(map[string]map[string]row)
			s.byID[name], s.byGroup[name] = byID, byGroup
		}
		for id, r := range updates {
			if prior, found := byID[id]; found && (r.data == nil || r.group != prior.group) {
				delete(byGroup[prior.group], id)
				if len(byGroup[prior.group]) == 0 {
					delete(byGroup, prior.group)
				}
			}
			if r.data == nil {
				delete(byID, id)
				continue
			}
			byID[id] = r
			if r.group != "" {
				if byGroup[r.group] == nil {
					byGroup[r.group] = make(map[string]row)
				}
				byGroup[r.group][id] = r
			}
		}
	}
}

func (s memoryTx) matchTicketCount() (int, error) {
	saved := s.matches.byID[matchTickets]
	count := len(saved)
	for id, change := range s.matchChanges[matchTickets] {
		_, found := saved[id]
		if found && change.data == nil {
			count--
		}
		if !found && change.data != nil {
			count++
		}
	}
	return count, nil
}

func (s memoryTx) nextMatchOrder() (int64, error) {
	s.matches.order++
	return s.matches.order, nil
}

func (s memoryTx) insertMatchTicket(id string, ticket storedTicket) error {
	key := queueKey{ticket.Game, ticket.Mode, ticket.Region}
	if err := put(s, matchTickets, id, key.storeKey(), ticket); err != nil {
		return err
	}
	for _, player := range ticket.Players {
		s.stageMatchRow(matchPlayers, row{id: player.Uuid, group: id, data: []byte("{}")})
	}
	return nil
}

func (s memoryTx) removeMatchTicket(id string) error {
	ticket, found, err := get[storedTicket](s, matchTickets, id)
	if err != nil || !found {
		return err
	}
	for _, player := range ticket.Players {
		if err := s.remove(matchPlayers, player.Uuid); err != nil {
			return err
		}
	}
	return s.remove(matchTickets, id)
}

func (s memoryTx) waitingBefore(queue string, order int64, now time.Time) (int32, error) {
	var count int32
	for _, r := range s.scanMatchRows(matchTickets, queue) {
		var ticket storedTicket
		if err := json.Unmarshal(r.data, &ticket); err != nil {
			return 0, err
		}
		if ticket.Order < order && ticket.Assignment == nil && ticket.Expires.After(now) {
			count++
		}
	}
	return count, nil
}
