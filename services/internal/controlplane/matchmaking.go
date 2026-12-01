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
	"sync"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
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
	id        string
	key       queueKey
	players   []*v1.PlayerRef
	expires   time.Time
	assigning bool
}

// LiveServer combines the KV heartbeat with the operator's observed Ready phase.
type LiveServer struct {
	Event *v1.ServerHeartbeatEvent
	Ready bool
}

type matchmaker struct {
	mu           sync.Mutex
	waiting      []*ticket
	byPlayer     map[string]*ticket
	reservations map[string]map[string]time.Time
	timeout      time.Duration
	reserveFor   time.Duration
}

func newMatchmaker(timeout, reserveFor time.Duration) *matchmaker {
	return &matchmaker{
		byPlayer: make(map[string]*ticket), reservations: make(map[string]map[string]time.Time),
		timeout: timeout, reserveFor: reserveFor,
	}
}

func (m *matchmaker) enqueue(key queueKey, players []*v1.PlayerRef, now time.Time) (*ticket, int32, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	for _, p := range players {
		if existing := m.byPlayer[p.Uuid]; existing != nil {
			same := existing.key == key && slices.EqualFunc(existing.players, players,
				func(a, b *v1.PlayerRef) bool { return a.Uuid == b.Uuid })
			if same {
				return existing, m.position(existing), nil
			}
			return nil, 0, rpcError(connect.CodeAlreadyExists, "a player already has an active ticket")
		}
	}
	if len(m.waiting) >= 10000 {
		return nil, 0, rpcError(connect.CodeResourceExhausted, "matchmaking is at capacity")
	}
	t := &ticket{id: uuid.NewString(), key: key, players: players, expires: now.Add(m.timeout)}
	m.waiting = append(m.waiting, t)
	for _, p := range players {
		m.byPlayer[p.Uuid] = t
	}
	return t, m.position(t), nil
}

func (m *matchmaker) position(t *ticket) int32 {
	var position int32
	for _, queued := range m.waiting {
		if queued.key == t.key {
			position++
		}
		if queued == t {
			return position
		}
	}
	return 0
}

func (m *matchmaker) find(player string, now time.Time) (*ticket, int32) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	if active := m.byPlayer[player]; active != nil {
		return active, m.position(active)
	}
	return nil, 0
}

func (m *matchmaker) remove(player string, now time.Time) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	t := m.byPlayer[player]
	if t == nil {
		return true
	}
	if t.assigning {
		return false
	}
	m.removeTicket(t)
	return true
}

func (m *matchmaker) removeTicket(t *ticket) {
	for _, p := range t.players {
		delete(m.byPlayer, p.Uuid)
	}
	m.waiting = slices.DeleteFunc(m.waiting, func(candidate *ticket) bool { return candidate == t })
}

func (m *matchmaker) expire(now time.Time) {
	m.waiting = slices.DeleteFunc(m.waiting, func(t *ticket) bool {
		if t.assigning || t.expires.After(now) {
			return false
		}
		for _, player := range t.players {
			delete(m.byPlayer, player.Uuid)
		}
		return true
	})
}

func (m *matchmaker) current(now time.Time, live []LiveServer) []*ticket {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	for _, reservations := range m.reservations {
		for player, until := range reservations {
			if !until.After(now) {
				delete(reservations, player)
			}
		}
	}
	for _, server := range live {
		for _, connected := range server.Event.GetHeartbeat().GetPlayers() {
			delete(m.reservations[server.Event.GetServerId()], connected.GetUuid())
		}
	}
	for id, players := range m.reservations {
		if len(players) == 0 {
			delete(m.reservations, id)
		}
	}
	return slices.Clone(m.waiting)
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
		open := int(event.Heartbeat.OpenSlots) - len(reservations)
		if open < len(party) || partyAlreadyPresent(event.Heartbeat.Players, party, reservations) {
			continue
		}
		population := len(event.Heartbeat.Players) + len(reservations)
		local := key.region != "" && key.region == event.Region
		if best == nil || local && !bestLocal || local == bestLocal &&
			(population > bestPopulation || population == bestPopulation && event.ServerId < best.ServerId) {
			best, bestLocal, bestPopulation = event, local, population
		}
	}
	return best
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

func (m *matchmaker) claim(t *ticket, live []LiveServer, now time.Time) *v1.PlayerAssignmentEvent {
	m.mu.Lock()
	defer m.mu.Unlock()
	if t.assigning || m.byPlayer[t.players[0].Uuid] != t || !t.expires.After(now) {
		return nil
	}
	server := selectServer(t.key, t.players, live, m.reservations)
	if server == nil {
		return nil
	}
	t.assigning = true
	if m.reservations[server.ServerId] == nil {
		m.reservations[server.ServerId] = make(map[string]time.Time)
	}
	for _, player := range t.players {
		m.reservations[server.ServerId][player.Uuid] = now.Add(m.reserveFor)
	}
	return &v1.PlayerAssignmentEvent{
		Players: t.players, TicketId: t.id, ServerId: server.ServerId, Address: server.Address,
	}
}

func (m *matchmaker) finish(t *ticket, assignment *v1.PlayerAssignmentEvent, sent bool, now time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	t.assigning = false
	reservations := m.reservations[assignment.ServerId]
	if sent {
		for _, player := range t.players {
			reservations[player.Uuid] = now.Add(m.reserveFor)
		}
		m.removeTicket(t)
		return
	}
	for _, player := range t.players {
		delete(reservations, player.Uuid)
	}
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
	if len(roster) > fleet.capacity {
		return nil, rpcError(connect.CodeFailedPrecondition, "party is larger than the fleet's server capacity")
	}
	if err := s.validateRoster(ctx, roster); err != nil {
		if errors.Is(err, errRosterChanged) {
			err = rpcError(connect.CodePermissionDenied, "the party leader must enqueue the current party")
		}
		return nil, err
	}
	t, position, err := s.matches.enqueue(key, roster, s.now())
	if err != nil {
		return nil, err
	}
	estimate := s.config.DefaultBootTime
	if live, err := s.liveServers(ctx); err == nil && s.matches.hasCapacity(key, roster, live) {
		estimate = time.Second
	}
	seconds := int32(min(math.MaxInt32, math.Ceil(min(estimate, s.config.TicketTimeout).Seconds())))
	return connect.NewResponse(&v1.EnqueueResponse{TicketId: t.id, Position: position, EstimatedWaitSeconds: seconds}), nil
}

func (m *matchmaker) hasCapacity(key queueKey, roster []*v1.PlayerRef, live []LiveServer) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return selectServer(key, roster, live, m.reservations) != nil
}

// Dequeue removes a waiting ticket for every member of its roster.
func (s *Service) Dequeue(_ context.Context, req *connect.Request[v1.DequeueRequest]) (*connect.Response[v1.DequeueResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if !s.matches.remove(id, s.now()) {
		return nil, rpcError(connect.CodeFailedPrecondition, "assignment is already in progress")
	}
	return connect.NewResponse(&v1.DequeueResponse{}), nil
}

// GetTicket returns the active ticket and its position within a regional queue.
func (s *Service) GetTicket(_ context.Context, req *connect.Request[v1.GetTicketRequest]) (*connect.Response[v1.GetTicketResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	response := &v1.GetTicketResponse{}
	if ticket, position := s.matches.find(id, s.now()); ticket != nil {
		response.TicketId, response.GameType, response.Mode, response.Position =
			ticket.id, ticket.key.game, ticket.key.mode, position
	}
	return connect.NewResponse(response), nil
}

type fleetQueue struct {
	fleet    *api.ServerFleet
	key      queueKey
	capacity int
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
			capacity: int(cmp.Or(spec.MaxPlayers, 20)),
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

func (s *Service) validateRoster(ctx context.Context, roster []*v1.PlayerRef) error {
	return s.store.Read(ctx, func(tx transaction) error {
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
	})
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
	entries := make(map[string]*v1.QueueStatus, len(fleets))
	result := &v1.GetQueuesResponse{}
	for _, fleet := range fleets {
		status := &v1.QueueStatus{GameType: fleet.key.game, Mode: fleet.key.mode}
		entries[fleet.fleet.Name] = status
		result.Queues = append(result.Queues, status)
	}
	s.matches.countQueues(entries, live, s.now())
	return connect.NewResponse(result), nil
}

func (m *matchmaker) countQueues(entries map[string]*v1.QueueStatus, live []LiveServer, now time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	for _, t := range m.waiting {
		if entry := entries[t.key.fleet()]; entry != nil {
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
		if joinable(server) && int(hb.OpenSlots) > len(m.reservations[event.ServerId]) {
			entry.OpenServers++
		}
	}
}

func (s *Service) liveServers(ctx context.Context) ([]LiveServer, error) {
	live := s.bus.Servers()
	err := s.store.Read(ctx, func(tx transaction) error {
		for i := range live {
			event := live[i].Event
			if event.GetKind() != v1.ServerKind_SERVER_KIND_MINIGAME {
				continue
			}
			record, found, err := get[serverRecord](tx, servers, event.GetServerId())
			if err != nil {
				return err
			}
			if found && !record.Deleting && record.Server.Phase == v1.ServerPhase_SERVER_PHASE_READY &&
				record.Server.Address != nil && proto.Equal(record.Server.Address, event.GetAddress()) {
				live[i].Ready = true
			}
		}
		return nil
	})
	return live, err
}

func (s *Service) assignTickets(ctx context.Context, live []LiveServer) error {
	processed := 0
	for _, ticket := range s.matches.current(s.now(), live) {
		if processed >= 64 || ctx.Err() != nil {
			break
		}
		assignment := s.matches.claim(ticket, live, s.now())
		if assignment == nil {
			continue
		}
		processed++
		err := s.validateRoster(ctx, ticket.players)
		if err == nil {
			err = s.publishAssignment(ctx, assignment)
		}
		s.matches.finish(ticket, assignment, err == nil, s.now())
		if errors.Is(err, errRosterChanged) {
			s.matches.discard(ticket)
		} else if err != nil {
			return err
		}
	}
	return nil
}

func (m *matchmaker) discard(t *ticket) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.byPlayer[t.players[0].Uuid] == t && !t.assigning {
		m.removeTicket(t)
	}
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
	waiting := s.matches.unmet(live, s.now())
	var failures []error
	for _, queue := range fleets {
		desired := packedDemand(waiting[queue.fleet.Name], queue.capacity, int(queue.fleet.Spec.MaxReplicas))
		if err := s.setDemand(ctx, queue.fleet, desired); err != nil {
			failures = append(failures, err)
		}
	}
	return errors.Join(failures...)
}

func (m *matchmaker) unmet(live []LiveServer, now time.Time) map[string][]int {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.expire(now)
	unmet := make(map[string][]int)
	for _, ticket := range m.waiting {
		if !ticket.assigning && selectServer(ticket.key, ticket.players, live, m.reservations) == nil {
			fleet := ticket.key.fleet()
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
	err := s.kube.Patch(ctx, updated, client.MergeFrom(fleet))
	if kerrors.IsNotFound(err) {
		return nil
	}
	if err != nil {
		key := types.NamespacedName{Name: fleet.Name, Namespace: fleet.Namespace}
		return fmt.Errorf("patch demand for %s: %w", key, err)
	}
	return nil
}
