package controlplane

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"math"
	"slices"
	"strconv"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/validation"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const assignmentSubject = "nexus.player.assign"

type queueKey struct{ game, mode, region string }

func (key queueKey) fleet() string { return key.game + "-" + key.mode }

type ticket struct {
	id       string
	order    int64
	dirty    bool
	key      queueKey
	players  []*v1.PlayerRef
	enqueued time.Time
	expires  time.Time
	assigned *ticketAssignment
}

type ticketAssignment struct {
	event       *v1.PlayerAssignmentEvent
	deadline    time.Time
	nextPublish time.Time
	backoff     time.Duration
}

// LiveServer combines the KV heartbeat with the operator's observed Ready phase.
type LiveServer struct {
	Event *v1.ServerHeartbeatEvent
	Ready bool
}

type matchmaker struct {
	waiting             []*ticket
	byPlayer            map[string]*ticket
	reservations        map[string]map[string]time.Time
	reserveFor          time.Duration
	deletedTickets      []string
	seatClaims          map[string]seatReservation
	newReservations     map[string]seatReservation
	deletedReservations []string
}

func newMatchmaker(reserveFor time.Duration) *matchmaker {
	return &matchmaker{
		byPlayer: make(map[string]*ticket), reservations: make(map[string]map[string]time.Time),
		reserveFor: reserveFor,
		seatClaims: make(map[string]seatReservation), newReservations: make(map[string]seatReservation),
	}
}

func (m *matchmaker) forgetTicket(t *ticket) {
	m.deletedTickets = append(m.deletedTickets, t.id)
	for _, p := range t.players {
		delete(m.byPlayer, p.Uuid)
	}
}

func (m *matchmaker) removeTicket(t *ticket) {
	m.forgetTicket(t)
	m.waiting = slices.DeleteFunc(m.waiting, func(candidate *ticket) bool { return candidate == t })
}

func (m *matchmaker) expire(now time.Time) {
	m.waiting = slices.DeleteFunc(m.waiting, func(t *ticket) bool {
		if t.expires.After(now) || t.assigned != nil && t.assigned.deadline.After(now) {
			return false
		}
		m.forgetTicket(t)
		return true
	})
}

func (m *matchmaker) current(now time.Time, location func(string) string) []*ticket {
	var candidates []*ticket
	m.waiting = slices.DeleteFunc(m.waiting, func(t *ticket) bool {
		assignment := t.assigned
		switch {
		case assignment == nil:
			if t.expires.After(now) {
				candidates = append(candidates, t)
			}
		case !slices.ContainsFunc(t.players, func(p *v1.PlayerRef) bool {
			return location(p.Uuid) != assignment.event.ServerId
		}):
			// Keep seats reserved until the heartbeat includes these players or the reservation expires.
			m.forgetTicket(t)
			return true
		case !assignment.deadline.After(now):
			t.assigned = nil
			t.dirty = true
		case !assignment.nextPublish.After(now):
			candidates = append(candidates, t)
		}
		return false
	})
	m.expire(now)
	for id, seats := range m.seatClaims {
		if !seats.Deadline.After(now) {
			m.removeReservation(id)
		}
	}
	return candidates
}

func unconfirmed(event *v1.PlayerAssignmentEvent, location func(string) string) []*v1.PlayerRef {
	var players []*v1.PlayerRef
	for _, player := range event.Players {
		if location(player.Uuid) != event.ServerId {
			players = append(players, player)
		}
	}
	return players
}

func joinable(server LiveServer) bool {
	heartbeat := server.Event.GetHeartbeat()
	address := server.Event.GetAddress()
	state := heartbeat.GetGameState()
	return server.Ready && server.Event.GetKind() == v1.ServerKind_SERVER_KIND_MINIGAME &&
		address.GetHost() != "" && address.GetPort() > 0 && heartbeat.GetOpenSlots() > 0 &&
		(state == v1.GameState_GAME_STATE_WAITING || state == v1.GameState_GAME_STATE_STARTING)
}

func selectServer(key queueKey, party []*v1.PlayerRef, live []LiveServer, reserved map[string]map[string]time.Time) *v1.ServerHeartbeatEvent {
	var best *v1.ServerHeartbeatEvent
	bestLocal, bestPopulation := false, -1
	for _, server := range live {
		event := server.Event
		if !joinable(server) || event.Fleet != key.fleet() || event.GameType != key.game {
			continue
		}
		reservations := reserved[event.ServerId]
		pending := pendingSeats(event.Heartbeat.Players, reservations)
		open := int(event.Heartbeat.OpenSlots) - pending
		if open < len(party) || partyAlreadyPresent(event.Heartbeat.Players, party, reservations) {
			continue
		}
		population := len(event.Heartbeat.Players) + pending
		local := key.region != "" && key.region == event.Region
		if best == nil || local && !bestLocal || local == bestLocal &&
			(population > bestPopulation || population == bestPopulation && event.ServerId < best.ServerId) {
			best, bestLocal, bestPopulation = event, local, population
		}
	}
	return best
}

func pendingSeats(connected []*v1.PlayerRef, reservations map[string]time.Time) int {
	pending := len(reservations)
	for _, player := range connected {
		if _, found := reservations[player.GetUuid()]; found {
			pending--
		}
	}
	return max(0, pending)
}

func partyAlreadyPresent(connected, party []*v1.PlayerRef, reserved map[string]time.Time) bool {
	for _, player := range party {
		if _, found := reserved[player.Uuid]; found ||
			slices.ContainsFunc(connected, func(ref *v1.PlayerRef) bool { return ref.GetUuid() == player.Uuid }) {
			return true
		}
	}
	return false
}

func (m *matchmaker) claim(t *ticket, live []LiveServer, now time.Time, location func(string) string) *v1.PlayerAssignmentEvent {
	if m.byPlayer[t.players[0].Uuid] != t {
		return nil
	}
	if assignment := t.assigned; assignment != nil {
		if assignment.nextPublish.After(now) || !assignment.deadline.After(now) {
			return nil
		}
		players := unconfirmed(assignment.event, location)
		if len(players) == 0 {
			m.removeTicket(t)
			return nil
		}
		t.dirty = true
		assignment.nextPublish = now.Add(assignment.backoff)
		assignment.backoff = min(2*assignment.backoff, 4*time.Second)
		return &v1.PlayerAssignmentEvent{
			Players: players, TicketId: t.id, ServerId: assignment.event.ServerId, Address: assignment.event.Address,
			Match: assignment.event.Match,
		}
	}
	if !t.expires.After(now) {
		return nil
	}
	server := selectServer(t.key, t.players, live, m.reservations)
	if server == nil {
		return nil
	}
	deadline := now.Add(m.reserveFor)
	seats := seatReservation{Server: server.ServerId, Deadline: deadline}
	for _, player := range t.players {
		seats.Players = append(seats.Players, player.Uuid)
	}
	m.addReservation(t.id, seats)
	m.newReservations[t.id] = seats
	t.dirty = true
	event := &v1.PlayerAssignmentEvent{
		Players: t.players, TicketId: t.id, ServerId: server.ServerId, Address: server.Address,
		Match: &v1.MatchAssignment{
			TicketId: t.id, ServerId: server.ServerId, GameType: t.key.game, Mode: t.key.mode, Party: t.players,
		},
	}
	t.assigned = &ticketAssignment{
		event: event, deadline: deadline, nextPublish: now.Add(time.Second), backoff: 2 * time.Second,
	}
	return event
}

// Enqueue adds a player or their entire party to the requested game queue.
func (s *Service) Enqueue(ctx context.Context, req *connect.Request[v1.EnqueueRequest]) (*connect.Response[v1.EnqueueResponse], error) {
	msg := req.Msg
	if len(msg.Players) == 0 || len(msg.Players) > maxPartySize {
		return nil, invalid("queue roster must contain 1 to 64 players")
	}
	roster := make([]*v1.PlayerRef, 0, len(msg.Players))
	seen := make(map[string]bool, len(msg.Players))
	for _, raw := range msg.Players {
		ref, err := playerReference(raw)
		if err != nil {
			return nil, err
		}
		if seen[ref.Uuid] {
			return nil, invalid("duplicate player in queue roster")
		}
		seen[ref.Uuid] = true
		roster = append(roster, ref)
	}
	key := queueKey{game: msg.GameType, mode: msg.Mode, region: msg.Region}
	fleet, resolved, err := s.queueFleet(ctx, key)
	if err != nil {
		return nil, err
	}
	key = resolved
	if !fleet.bedrockAllowed && s.hasBedrockPlayer(roster) {
		return nil, rpcError(connect.CodeFailedPrecondition, "this queue is open to Java Edition players only")
	}
	windows, err := s.seasonalModeWindows(ctx, s.now())
	if err != nil {
		return nil, err
	}
	if !modeOpen(windows, key) {
		return nil, rpcError(connect.CodeFailedPrecondition, "this seasonal queue is closed")
	}
	if len(roster) > fleet.capacity {
		return nil, rpcError(connect.CodeFailedPrecondition, "party is larger than the fleet's server capacity")
	}
	live, _ := s.liveServers(ctx)
	estimate := s.config.DefaultBootTime
	var ticketID string
	var position int32
	order, err := s.readQueueOrdering(ctx, key.storeKey(), roster, s.now())
	if err != nil {
		return nil, err
	}
	err = s.store.WriteMatches(ctx, func(tx transaction) error {
		if err := validateRoster(tx, roster); err != nil {
			if errors.Is(err, errRosterChanged) {
				return rpcError(connect.CodePermissionDenied, "the party leader must enqueue the current party")
			}
			return err
		}
		now := s.now()
		var err error
		ticketID, position, err = enqueueMatchTicket(tx, key, roster, now, s.config.TicketTimeout, order)
		if err != nil {
			return err
		}
		if capacity, err := enqueueCapacity(tx, key, roster, live, now); err != nil {
			return err
		} else if capacity {
			estimate = time.Second
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	seconds := int32(min(math.MaxInt32, math.Ceil(min(estimate, s.config.TicketTimeout).Seconds())))
	return connect.NewResponse(&v1.EnqueueResponse{TicketId: ticketID, Position: position, EstimatedWaitSeconds: seconds}), nil
}

// Dequeue removes a waiting ticket for every member of its roster.
func (s *Service) Dequeue(ctx context.Context, req *connect.Request[v1.DequeueRequest]) (*connect.Response[v1.DequeueResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if err := s.store.WriteMatches(ctx, func(tx transaction) error {
		removed, err := dequeueMatchTicket(tx, id, s.now())
		if err == nil && !removed {
			return rpcError(connect.CodeFailedPrecondition, "assignment is already in progress")
		}
		return err
	}); err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.DequeueResponse{}), nil
}

// GetTicket returns the active ticket and its position within a regional queue.
func (s *Service) GetTicket(ctx context.Context, req *connect.Request[v1.GetTicketRequest]) (*connect.Response[v1.GetTicketResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	response := &v1.GetTicketResponse{}
	now := s.now()
	var current storedTicket
	var queue []record[storedTicket]
	if err := s.store.Read(ctx, func(tx transaction) error {
		active, err := matchTicketFor(tx, id)
		if err != nil || active.id == "" || !active.value.alive(now) {
			return err
		}
		current = active.value
		response.TicketId, response.GameType, response.Mode = active.id, current.Game, current.Mode
		if s.supporters == nil || s.config.PriorityMaxWait == 0 || current.Assignment != nil {
			response.Position, err = matchPosition(tx, current, now, queueOrdering{})
		} else {
			key := queueKey{current.Game, current.Mode, current.Region}
			queue, err = scan[storedTicket](tx, matchTickets, key.storeKey())
		}
		return err
	}); err != nil {
		return nil, err
	}
	if queue != nil {
		order := s.queuePriorities(ctx, queuePlayers(queue, nil, now), now)
		response.Position = order.position(current, queue, now)
	}
	return connect.NewResponse(response), nil
}

type fleetQueue struct {
	fleet          *api.ServerFleet
	key            queueKey
	capacity       int
	bedrockAllowed bool
}

func (s *Service) queues(ctx context.Context) ([]fleetQueue, error) {
	var fleets api.ServerFleetList
	var templates api.ServerTemplateList
	if err := s.catalog.List(ctx, &fleets, client.InNamespace(s.config.Namespace)); err != nil {
		return nil, err
	}
	if err := s.catalog.List(ctx, &templates, client.InNamespace(s.config.Namespace)); err != nil {
		return nil, err
	}
	minigames := make(map[string]api.ServerTemplateSpec)
	for _, t := range templates.Items {
		if t.Spec.Kind == api.KindMinigame {
			minigames[t.Name] = t.Spec
		}
	}
	var result []fleetQueue
	for i := range fleets.Items {
		fleet := &fleets.Items[i]
		spec, ok := minigames[fleet.Spec.TemplateRef]
		if !ok || !validLabel(spec.GameType) {
			continue
		}
		mode, ok := strings.CutPrefix(fleet.Name, spec.GameType+"-")
		if !ok || !validLabel(mode) {
			continue
		}
		result = append(result, fleetQueue{
			fleet: fleet, key: queueKey{game: spec.GameType, mode: mode},
			capacity:       int(cmp.Or(spec.MaxPlayers, 20)),
			bedrockAllowed: allowsBedrock(mode, spec.DefaultSettings, fleet.Spec.Settings),
		})
	}
	slices.SortFunc(result, func(a, b fleetQueue) int { return cmp.Compare(a.fleet.Name, b.fleet.Name) })
	return result, nil
}

func (s *Service) queueFleet(ctx context.Context, key queueKey) (fleetQueue, queueKey, error) {
	if !validLabel(key.game) || key.mode != "" && !validLabel(key.mode) ||
		key.region != "" && len(validation.IsValidLabelValue(key.region)) != 0 {
		return fleetQueue{}, key, invalid("invalid game_type, mode or region")
	}
	fleets, err := s.queues(ctx)
	if err != nil {
		return fleetQueue{}, key, err
	}
	var selected fleetQueue
	priority := 0
	for _, candidate := range fleets {
		if candidate.key.game != key.game || key.mode != "" && candidate.key.mode != key.mode {
			continue
		}
		p := 1
		switch candidate.key.mode {
		case "default":
			p = 2
		case "solo":
			p = 3
		}
		if p > priority {
			priority, selected = p, candidate
		}
	}
	if selected.fleet == nil {
		return fleetQueue{}, key, rpcError(connect.CodeNotFound, "matchmaking queue does not exist")
	}
	key.mode = selected.key.mode
	return selected, key, nil
}

var errRosterChanged = errors.New("party roster changed")

func validateRoster(tx transaction, roster []*v1.PlayerRef) error {
	party, err := partyFor(tx, roster[0].Uuid)
	if err != nil {
		return err
	}
	if party == nil && len(roster) == 1 {
		return nil
	}
	if party == nil || party.Leader.Uuid != roster[0].Uuid || len(party.Members) != len(roster) {
		return errRosterChanged
	}
	for _, player := range roster {
		if !slices.ContainsFunc(party.Members, func(member *v1.PlayerRef) bool { return member.Uuid == player.Uuid }) {
			return errRosterChanged
		}
	}
	return nil
}

// GetQueues returns counts across regions for each defined game and mode.
func (s *Service) GetQueues(ctx context.Context, _ *connect.Request[v1.GetQueuesRequest]) (*connect.Response[v1.GetQueuesResponse], error) {
	fleets, err := s.queues(ctx)
	if err != nil {
		return nil, err
	}
	live, err := s.liveServers(ctx)
	if err != nil {
		return nil, err
	}
	windows, err := s.seasonalModeWindows(ctx, s.now())
	if err != nil {
		return nil, err
	}
	entries := make(map[string]*v1.QueueStatus, len(fleets))
	result := &v1.GetQueuesResponse{}
	for _, fleet := range fleets {
		if !modeOpen(windows, fleet.key) {
			continue
		}
		status := &v1.QueueStatus{GameType: fleet.key.game, Mode: fleet.key.mode}
		entries[fleet.fleet.Name] = status
		result.Queues = append(result.Queues, status)
	}
	if err := s.readMatches(ctx, func(m *matchmaker) { m.countQueues(entries, live, s.now()) }); err != nil {
		return nil, err
	}
	return connect.NewResponse(result), nil
}

func (m *matchmaker) countQueues(entries map[string]*v1.QueueStatus, live []LiveServer, now time.Time) {
	m.expire(now)
	for _, t := range m.waiting {
		if entry := entries[t.key.fleet()]; entry != nil && t.assigned == nil {
			entry.PlayersQueued += int32(len(t.players))
		}
	}
	for _, server := range live {
		event := server.Event
		entry := entries[event.GetFleet()]
		if entry == nil || !server.Ready {
			continue
		}
		hb := event.GetHeartbeat()
		if hb.GetGameState() == v1.GameState_GAME_STATE_IN_GAME {
			entry.PlayersInGame += int32(len(hb.GetPlayers()))
		}
		if joinable(server) && int(hb.OpenSlots) > pendingSeats(hb.GetPlayers(), m.reservations[event.ServerId]) {
			entry.OpenServers++
		}
	}
}

func (s *Service) liveServers(ctx context.Context) ([]LiveServer, error) {
	live := s.bus.Servers()
	var ids []string
	for _, server := range live {
		if server.Event.GetKind() == v1.ServerKind_SERVER_KIND_MINIGAME {
			ids = append(ids, server.Event.GetServerId())
		}
	}
	if len(ids) == 0 {
		return live, nil
	}
	err := s.store.Read(ctx, func(tx transaction) error {
		records, err := matchReadyAddresses(tx, ids)
		if err != nil {
			return err
		}
		for i, server := range live {
			if address := records[server.Event.GetServerId()]; address != nil && server.Event.GetKind() == v1.ServerKind_SERVER_KIND_MINIGAME &&
				proto.Equal(address, server.Event.GetAddress()) {
				live[i].Ready = true
			}
		}
		return nil
	})
	return live, err
}

type dispatchQueue struct {
	key     string
	tickets []*ticket
}

// dispatchQueues preserves ticket order within each queue and rotates the
// first turn past the last queue served by the preceding committed pass.
func dispatchQueues(tickets []*ticket, after string) []dispatchQueue {
	byKey := make(map[string][]*ticket)
	keys := make([]string, 0)
	for _, t := range tickets {
		key := t.key.storeKey()
		if _, seen := byKey[key]; !seen {
			keys = append(keys, key)
		}
		byKey[key] = append(byKey[key], t)
	}
	slices.Sort(keys)
	start, found := slices.BinarySearch(keys, after)
	if found {
		start++
	}
	queues := make([]dispatchQueue, 0, len(keys))
	for i := range keys {
		key := keys[(start+i)%len(keys)]
		queues = append(queues, dispatchQueue{key: key, tickets: byKey[key]})
	}
	return queues
}

func (s *Service) dispatchBudget(backlog int) int {
	// Aim to drain the eligible backlog over four ticks, bounded by the
	// configured transaction size. The base limit covers normal traffic.
	return min(s.config.DispatchMaxBatchSize, max(s.config.DispatchBatchSize, (backlog+3)/4))
}

func (s *Service) assignTickets(ctx context.Context, live []LiveServer) error {
	s.dispatchMu.Lock()
	defer s.dispatchMu.Unlock()
	type delivery struct {
		event    *v1.PlayerAssignmentEvent
		deadline time.Time
	}
	var deliveries []delivery
	var waits []float64
	var oldest time.Duration
	now := s.now()
	windows, err := s.seasonalModeWindows(ctx, now)
	if err != nil {
		return err
	}
	fleets, err := s.queues(ctx)
	if err != nil {
		return err
	}
	javaOnly := make(map[string]bool)
	for _, fleet := range fleets {
		if !fleet.bedrockAllowed {
			javaOnly[fleet.key.fleet()] = true
		}
	}
	ranked := s.rankedCandidates(ctx, live, now)
	capacity := make(map[string][]LiveServer)
	for _, server := range live {
		if joinable(server) {
			capacity[server.Event.Fleet] = append(capacity[server.Event.Fleet], server)
		}
	}
	order, err := s.readQueueOrdering(ctx, "", nil, now)
	if err != nil {
		return err
	}
	after := s.dispatchAfter
	err = s.writeMatches(ctx, func(tx transaction, m *matchmaker) error {
		now := s.now()
		tickets := m.current(now, s.bus.PlayerServer)
		order.sort(tickets, now)
		for _, t := range tickets {
			if t.assigned == nil {
				oldest = max(oldest, now.Sub(t.enqueued))
			}
		}
		budget := s.dispatchBudget(len(tickets))
		queues := dispatchQueues(tickets, after)
		for len(queues) > 0 && len(deliveries) < budget {
			active := queues[:0]
			for _, queue := range queues {
				for len(queue.tickets) > 0 && len(deliveries) < budget {
					if err := ctx.Err(); err != nil {
						return err
					}
					ticket := queue.tickets[0]
					queue.tickets = queue.tickets[1:]
					if javaOnly[ticket.key.fleet()] && s.hasBedrockPlayer(ticket.players) {
						m.discard(ticket)
						continue
					}
					candidates := capacity[ticket.key.fleet()]
					if ticket.assigned == nil {
						if !modeOpen(windows, ticket.key) {
							m.discard(ticket)
							continue
						}
						candidates = ranked.filter(m, ticket, candidates, now)
					}
					fresh := ticket.assigned == nil
					event := m.claim(ticket, candidates, now, s.bus.PlayerServer)
					if event == nil {
						continue
					}
					if err := validateRoster(tx, ticket.players); errors.Is(err, errRosterChanged) {
						m.discard(ticket)
						continue
					} else if err != nil {
						return err
					}
					if fresh {
						waits = append(waits, max(0, now.Sub(ticket.enqueued).Seconds()))
					}
					deliveries = append(deliveries, delivery{event, ticket.assigned.deadline})
					after = queue.key
					break
				}
				if len(queue.tickets) > 0 {
					active = append(active, queue)
				}
			}
			queues = active
		}
		return nil
	})
	if err != nil {
		return err
	}
	s.dispatchAfter = after
	oldestWait.Set(oldest.Seconds())
	for _, wait := range waits {
		assignmentWait.Observe(wait)
	}
	var failures []error
	for _, delivery := range deliveries {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if remaining := delivery.deadline.Sub(s.now()); remaining > 0 {
			publish, cancel := context.WithTimeout(ctx, remaining)
			err := s.publishAssignment(publish, delivery.event)
			cancel()
			if err != nil {
				failures = append(failures, err)
			}
		}
	}
	return errors.Join(failures...)
}

func (m *matchmaker) discard(t *ticket) {
	if t.assigned != nil {
		m.removeReservation(t.id)
	}
	m.removeTicket(t)
}

func (s *Service) publishAssignment(ctx context.Context, assignment *v1.PlayerAssignmentEvent) error {
	payload, err := proto.Marshal(assignment)
	if err != nil {
		return err
	}
	publish, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	return s.bus.Publish(publish, assignmentSubject, payload)
}

func (s *Service) reconcileDemand(ctx context.Context) error {
	fleets, err := s.queues(ctx)
	if err != nil {
		return err
	}
	live, err := s.liveServers(ctx)
	if err != nil {
		return err
	}
	now := s.now()
	ranked := s.rankedCandidates(ctx, live, now)
	capacities := make(map[string]int, len(fleets))
	for _, queue := range fleets {
		capacities[queue.fleet.Name] = queue.capacity
	}
	var waiting map[string][]int
	if err := s.readMatches(ctx, func(m *matchmaker) { waiting = m.unmet(live, now, ranked, capacities) }); err != nil {
		return err
	}
	var failures []error
	for _, queue := range fleets {
		desired := packedDemand(waiting[queue.fleet.Name], queue.capacity, int(queue.fleet.Spec.MaxReplicas))
		if err := s.setDemand(ctx, queue.fleet, desired); err != nil {
			failures = append(failures, err)
		}
	}
	return errors.Join(failures...)
}

func (m *matchmaker) unmet(live []LiveServer, now time.Time, ranked rankedCandidates, capacities map[string]int) map[string][]int {
	m.expire(now)
	unmet := make(map[string][]int)
	for _, ticket := range m.waiting {
		fleet := ticket.key.fleet()
		if ticket.assigned == nil && ranked.needsCapacity(m, ticket, live, capacities[fleet], now) {
			unmet[fleet] = append(unmet[fleet], len(ticket.players))
		}
	}
	return unmet
}

func packedDemand(parties []int, slots, maxReplicas int) int {
	if slots <= 0 || maxReplicas <= 0 {
		return 0
	}
	slices.SortFunc(parties, func(a, b int) int { return cmp.Compare(b, a) })
	var capacity []int
	for _, size := range parties {
		if size > slots {
			continue
		}
		index := slices.IndexFunc(capacity, func(free int) bool { return free >= size })
		if index >= 0 {
			capacity[index] -= size
		} else if len(capacity) < maxReplicas {
			capacity = append(capacity, slots-size)
		}
	}
	return len(capacity)
}

func (s *Service) setDemand(ctx context.Context, fleet *api.ServerFleet, demand int) error {
	const annotation = api.AnnotationFleetDemand
	value := strconv.Itoa(demand)
	current := fleet.Annotations[annotation]
	if current == value || demand == 0 && current == "" {
		return nil
	}
	updated := fleet.DeepCopy()
	if updated.Annotations == nil {
		updated.Annotations = make(map[string]string)
	}
	if demand == 0 {
		delete(updated.Annotations, annotation)
	} else {
		updated.Annotations[annotation] = value
	}
	err := s.kube.Patch(ctx, updated, client.MergeFromWithOptions(fleet, client.MergeFromWithOptimisticLock{}))
	if kerrors.IsNotFound(err) {
		return nil
	}
	if err != nil {
		key := types.NamespacedName{Name: fleet.Name, Namespace: fleet.Namespace}
		return fmt.Errorf("patch demand for %s: %w", key, err)
	}
	return nil
}
