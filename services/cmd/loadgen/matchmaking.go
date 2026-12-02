package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"google.golang.org/protobuf/proto"
)

type entry struct {
	queue
	players []*v1.PlayerRef
	started time.Time
	id      string
}

func rosterMix(players int) []entry {
	solos := ((players/4 + 3) / 4) * 4
	tickets := make([]entry, 0, solos+(players-solos)/4)
	for i := range solos {
		tickets = append(tickets, entry{queue: queues[i%2], players: []*v1.PlayerRef{ref(i)}})
	}
	for i := solos; i < players; i += 4 {
		tickets = append(tickets, entry{queue: queues[2], players: []*v1.PlayerRef{ref(i), ref(i + 1), ref(i + 2), ref(i + 3)}})
	}
	return tickets
}

func (f *fixture) matchmaking(ctx context.Context, output *json.Encoder) error {
	tickets := rosterMix(f.players)
	parties := 0
	for _, t := range tickets {
		if len(t.players) > 1 {
			parties++
		}
	}
	if err := f.measure(ctx, output, "matchmaking.seed_party", parties, 0, func(i int) error {
		roster := tickets[len(tickets)-parties+i].players
		for _, member := range roster[1:] {
			invite, err := f.playerAPI.InviteToParty(ctx, request(&v1.InviteToPartyRequest{
				LeaderUuid: roster[0].Uuid, Invitee: member,
			}, f.admin))
			if err != nil {
				return err
			}
			if _, err := f.playerAPI.AcceptPartyInvite(ctx, request(&v1.AcceptPartyInviteRequest{
				PlayerUuid: member.Uuid, PartyId: invite.Msg.GetParty().GetId(),
			}, f.admin)); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		return err
	}

	byID := make(map[string]*entry, len(tickets))
	first := time.Now()
	if err := f.measure(ctx, output, "matchmaking.enqueue_rpc", len(tickets), 0, func(i int) error {
		ticket := &tickets[i]
		ticket.started = time.Now()
		reply, err := f.queueAPI.Enqueue(ctx, request(&v1.EnqueueRequest{GameType: ticket.game, Mode: ticket.mode,
			Players: ticket.players, Region: "load"}, f.proxy))
		if err == nil {
			ticket.id = reply.Msg.TicketId
			if ticket.id == "" || reply.Msg.Position <= 0 {
				return errors.New("enqueue did not create a waiting ticket")
			}
		}
		return err
	}); err != nil {
		return err
	}
	for i := range tickets {
		ticket := &tickets[i]
		byID[ticket.id] = ticket
	}
	if len(byID) != len(tickets) {
		return errors.New("enqueue returned duplicate ticket IDs")
	}

	messages := make(chan *nats.Msg, len(tickets)*3)
	sub, err := f.conn.ChanSubscribe("nexus.player.assign", messages)
	if err != nil {
		return err
	}
	defer sub.Unsubscribe()
	if err := f.conn.FlushWithContext(ctx); err != nil {
		return err
	}

	occupants := make([][]*v1.PlayerRef, f.servers)
	capacity := max(8, (f.players*3+f.servers-1)/f.servers)
	refresh := func(ctx context.Context) error {
		for i, players := range occupants {
			if err := f.heartbeat(ctx, i, players, capacity); err != nil {
				return fmt.Errorf("refresh %s: %w", serverID(i), err)
			}
		}
		return nil
	}

	// Enqueue against zero seats to build the requested backlog, then open a
	// complete fleet. The mock proxy writes observed arrivals and updates the
	// heartbeat roster so later assignments cannot reuse occupied slots.
	released := time.Now()
	if err := refresh(ctx); err != nil {
		return err
	}
	ticker := time.NewTicker(8 * time.Second)
	defer ticker.Stop()
	watch, cancel := context.WithTimeout(ctx, f.assignmentTimeout)
	defer cancel()
	fromEnqueue, fromRelease := make(map[queue][]time.Duration), make(map[queue][]time.Duration)
	expected := make(map[queue]int)
	for _, ticket := range tickets {
		expected[ticket.queue]++
	}
	var failure error
receive:
	for len(byID) > 0 {
		select {
		case <-watch.Done():
			failure = fmt.Errorf("%d/%d tickets still unassigned: %w", len(byID), len(tickets), watch.Err())
			break receive
		case <-ticker.C:
			if err := refresh(watch); err != nil {
				failure = err
				break receive
			}
		case msg := <-messages:
			now := time.Now()
			var event v1.PlayerAssignmentEvent
			if err := proto.Unmarshal(msg.Data, &event); err != nil {
				return err
			}
			ticket, pending := byID[event.TicketId]
			if !pending {
				continue
			}
			index, err := strconv.Atoi(strings.TrimPrefix(event.ServerId, "load-"))
			if err != nil || index < 0 || index >= len(occupants) || queues[index%len(queues)] != ticket.queue ||
				event.GetMatch().GetMode() != ticket.mode || !sameRoster(ticket.players, event.GetMatch().GetParty()) ||
				len(occupants[index])+len(ticket.players) > capacity {
				return fmt.Errorf("unexpected assignment to %s for %s ticket %s", event.ServerId, ticket.mode, ticket.id)
			}
			delete(byID, event.TicketId)
			fromEnqueue[ticket.queue] = append(fromEnqueue[ticket.queue], now.Sub(ticket.started))
			fromRelease[ticket.queue] = append(fromRelease[ticket.queue], now.Sub(released))
			for _, player := range ticket.players {
				if err := f.location(watch, player, event.ServerId); err != nil {
					return err
				}
			}
			occupants[index] = append(occupants[index], ticket.players...)
			if err := f.heartbeat(watch, index, occupants[index], capacity); err != nil {
				return err
			}
		}
	}
	finished := time.Now()
	for _, q := range queues {
		short := expected[q] - len(fromEnqueue[q])
		failure = errors.Join(failure, reportMetric(output, "matchmaking.enqueue_to_assignment."+q.mode,
			finished.Sub(first), fromEnqueue[q], short, nil))
		failure = errors.Join(failure, reportMetric(output, "matchmaking.release_to_assignment."+q.mode,
			finished.Sub(released), fromRelease[q], short, nil))
	}
	if failure != nil {
		return failure
	}

	// Exercise the normal enqueue hot path against a populated live directory.
	return f.measure(ctx, output, "matchmaking.enqueue_with_live_servers", f.operations, 0, func(i int) error {
		_, err := f.queueAPI.Enqueue(ctx, request(&v1.EnqueueRequest{GameType: "duels", Mode: "casual",
			Players: []*v1.PlayerRef{ref(800000 + i)}, Region: "load"}, f.proxy))
		return err
	})
}
