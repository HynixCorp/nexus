package controlplane

import (
	"context"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func heartbeat(id, fleet, region string, ready bool, state v1.GameState, online, slots int) LiveServer {
	players := make([]*v1.PlayerRef, online)
	for i := range players {
		players[i] = &v1.PlayerRef{Uuid: id + string(rune('a'+i))}
	}
	return LiveServer{Ready: ready, Event: &v1.ServerHeartbeatEvent{
		ServerId: id, Fleet: fleet, Region: region, Kind: v1.ServerKind_SERVER_KIND_MINIGAME, GameType: "skywars",
		Address:   &v1.Address{Host: "10.1.0.1", Port: 25565},
		Heartbeat: &v1.InstanceHeartbeat{Players: players, MaxPlayers: 8, OpenSlots: int32(slots), GameState: state},
	}}
}

const waiting = v1.GameState_GAME_STATE_WAITING
const starting = v1.GameState_GAME_STATE_STARTING
const inGame = v1.GameState_GAME_STATE_IN_GAME

func TestSelectServer(t *testing.T) {
	t.Parallel()
	now := time.Now()
	fleet := "skywars-doubles"
	roster := []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: friendID}}
	tests := []struct {
		name, region, want string
		servers            []LiveServer
		reservations       map[string]map[string]time.Time
	}{
		{"packs the fullest server", "", "fuller", []LiveServer{
			heartbeat("empty", fleet, "", true, waiting, 0, 8),
			heartbeat("fuller", fleet, "", true, starting, 5, 3),
		}, nil},
		{"skips insufficient party slots", "", "available", []LiveServer{
			heartbeat("near-full", fleet, "", true, waiting, 7, 1),
			heartbeat("available", fleet, "", true, waiting, 4, 4),
		}, nil},
		{"skips wrong phase game state and fleet", "", "available", []LiveServer{
			heartbeat("not-ready", fleet, "", false, waiting, 4, 4),
			heartbeat("in-game", fleet, "", true, inGame, 6, 2),
			heartbeat("wrong-fleet", "skywars-solo", "", true, waiting, 5, 3),
			heartbeat("available", fleet, "", true, waiting, 1, 7),
		}, nil},
		{"prefers region", "east", "local", []LiveServer{
			heartbeat("far", fleet, "west", true, waiting, 5, 3),
			heartbeat("local", fleet, "east", true, waiting, 2, 6),
		}, nil},
		{"falls back to remote capacity", "east", "far", []LiveServer{
			heartbeat("far", fleet, "west", true, waiting, 5, 3),
			heartbeat("local", fleet, "east", true, waiting, 7, 1),
		}, nil},
		{"subtracts outstanding reservations", "", "", []LiveServer{
			heartbeat("reserved", fleet, "", true, waiting, 6, 2),
		}, map[string]map[string]time.Time{"reserved": {otherID: now}}},
		{"breaks ties by server id", "", "a", []LiveServer{
			heartbeat("z", fleet, "", true, waiting, 2, 6),
			heartbeat("a", fleet, "", true, waiting, 2, 6),
		}, nil},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			chosen := selectServer(queueKey{game: "skywars", mode: "doubles", region: test.region}, roster, test.servers, test.reservations)
			if chosen.GetServerId() != test.want {
				t.Fatalf("chosen %q, want %q", chosen.GetServerId(), test.want)
			}
		})
	}
}

func TestAssignmentRequiresLocationsAndRequeuesOnTimeout(t *testing.T) {
	t.Parallel()
	m := newMatchmaker(10 * time.Second)
	now := time.Now()
	key := queueKey{game: "skywars", mode: "doubles"}
	first := &ticket{id: "first", key: key, players: []*v1.PlayerRef{{Uuid: ownerID}}, expires: now.Add(time.Minute)}
	second := &ticket{id: "second", key: key, players: []*v1.PlayerRef{{Uuid: friendID}, {Uuid: otherID}}, expires: now.Add(time.Minute)}
	m.waiting = []*ticket{first, second}
	m.byPlayer[ownerID], m.byPlayer[friendID], m.byPlayer[otherID] = first, second, second
	live := []LiveServer{heartbeat("game", key.fleet(), "", true, waiting, 6, 2)}
	locations := map[string]string{}
	location := func(player string) string { return locations[player] }
	assigned := m.claim(first, live, now, location)
	if assigned == nil {
		t.Fatal("expected initial assignment")
	}
	if m.byPlayer[ownerID] != first || first.assigned == nil {
		t.Fatal("assignment needs a retained ticket")
	}
	if m.claim(second, live, now, location) != nil {
		t.Fatal("stale heartbeat caused overbooking")
	}
	if retry := m.claim(first, live, now.Add(500*time.Millisecond), location); retry != nil {
		t.Fatal("republished before backoff elapsed")
	}
	locations[ownerID] = "other-game"
	if retry := m.claim(first, live, now.Add(time.Second), location); !proto.Equal(retry, assigned) {
		t.Fatalf("missing assignment retry after backoff: %v", retry)
	}
	fresh := heartbeat("game", key.fleet(), "", true, waiting, 5, 2)
	fresh.Event.Heartbeat.Players = append(fresh.Event.Heartbeat.Players, &v1.PlayerRef{Uuid: ownerID})
	live = []LiveServer{fresh}
	m.current(now.Add(time.Second), location)
	if m.byPlayer[ownerID] != first {
		t.Fatal("a server heartbeat alone confirmed the ticket")
	}
	locations[ownerID] = "game"
	m.current(now.Add(time.Second), location)
	if m.byPlayer[ownerID] != nil {
		t.Fatal("a matching player location should confirm the ticket")
	}
	if m.claim(second, live, now.Add(time.Second), location) == nil {
		t.Fatal("fresh heartbeat should account for the joined player")
	}
	locations[friendID] = "game"
	retry := m.claim(second, live, now.Add(2*time.Second), location)
	if retry.GetTicketId() != second.id || len(retry.GetPlayers()) != 1 || retry.Players[0].Uuid != otherID {
		t.Fatalf("retry sent to an already-confirmed party member: %v", retry)
	}
	if match := retry.GetMatch(); match.GetTicketId() != second.id || match.GetServerId() != "game" ||
		match.GetGameType() != key.game || match.GetMode() != key.mode ||
		len(match.GetParty()) != 2 || match.GetParty()[0].GetUuid() != friendID || match.GetParty()[1].GetUuid() != otherID {
		t.Fatalf("retry lost its original matchmaking party: %v", match)
	}
	m.current(now.Add(12*time.Second), location)
	if m.byPlayer[friendID] != second || second.assigned != nil {
		t.Fatal("partial party assignment must return to the queue with its original ticket")
	}
	if len(m.reservations) != 0 {
		t.Fatalf("unused reservations remain after expiry: %v", m.reservations)
	}
}

func skywars() (*api.ServerTemplate, *api.ServerFleet) {
	template := &api.ServerTemplate{
		ObjectMeta: metav1.ObjectMeta{Name: "skywars", Namespace: "nexus"},
		Spec:       api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "skywars", Image: "nexus:dev", MaxPlayers: 8},
	}
	fleet := &api.ServerFleet{
		ObjectMeta: metav1.ObjectMeta{Name: "skywars-solo", Namespace: "nexus"},
		Spec:       api.ServerFleetSpec{TemplateRef: "skywars", MaxReplicas: 3, Buffer: 1},
	}
	return template, fleet
}

func TestMatchmakingPartyTicketAndFleetDemand(t *testing.T) {
	t.Parallel()
	template, fleet := skywars()
	s, bus := testService(t, template, fleet)
	request := &v1.EnqueueRequest{GameType: "skywars", Players: []*v1.PlayerRef{
		{Uuid: ownerID, Name: "Leader"}, {Uuid: friendID, Name: "Friend"},
	}}
	_, err := s.Enqueue(lobby(t), connect.NewRequest(request))
	code(t, err, connect.CodePermissionDenied)
	invite, err := s.InviteToParty(lobby(t), connect.NewRequest(&v1.InviteToPartyRequest{
		LeaderUuid: ownerID, Invitee: &v1.PlayerRef{Uuid: friendID, Name: "Friend"},
	}))
	must(t, err)
	_, err = s.AcceptPartyInvite(lobby(t), connect.NewRequest(&v1.AcceptPartyInviteRequest{
		PlayerUuid: friendID, PartyId: invite.Msg.Party.Id,
	}))
	must(t, err)
	queued, err := s.Enqueue(lobby(t), connect.NewRequest(request))
	must(t, err)
	duplicate, err := s.Enqueue(lobby(t), connect.NewRequest(request))
	must(t, err)
	if queued.Msg.TicketId != duplicate.Msg.TicketId || duplicate.Msg.Position != 1 {
		t.Fatalf("duplicate enqueue issued a new ticket: %v / %v", queued.Msg, duplicate.Msg)
	}
	ticket, err := s.GetTicket(lobby(t), connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: friendID}))
	must(t, err)
	if ticket.Msg.TicketId != queued.Msg.TicketId || ticket.Msg.Mode != "solo" {
		t.Fatalf("party member didn't share ticket: %v", ticket.Msg)
	}
	status, err := s.GetQueues(lobby(t), connect.NewRequest(&v1.GetQueuesRequest{}))
	must(t, err)
	if len(status.Msg.Queues) != 1 || status.Msg.Queues[0].PlayersQueued != 2 {
		t.Fatalf("unexpected queue counts: %v", status.Msg)
	}
	must(t, s.reconcileDemand(t.Context()))
	must(t, s.kube.Get(t.Context(), client.ObjectKeyFromObject(fleet), fleet))
	if fleet.Annotations[api.AnnotationFleetDemand] != "1" {
		t.Fatalf("expected demand for one server, got %v", fleet.Annotations)
	}
	instance := &api.MinecraftServer{
		ObjectMeta: metav1.ObjectMeta{Name: "skywars-1", Namespace: "nexus"},
		Spec:       api.MinecraftServerSpec{ServerID: "skywars-1", Kind: api.KindMinigame, Fleet: fleet.Name, TemplateRef: template.Name, GameType: "skywars"},
	}
	host := instance.Name + "." + s.config.PlayDomain
	if reply := resolve(t, s, host, "", false, false); reply.Server != nil {
		t.Fatalf("fleet member resolved before creation: %v", reply)
	}
	must(t, s.kube.Create(t.Context(), instance))
	phase(t, s, instance.Name, api.MinecraftServerStatus{Phase: api.PhaseReady, PodIP: "10.1.0.1", Port: 25565})
	if reply := resolve(t, s, host, "", false, false); reply.Server.GetId() != instance.Name {
		t.Fatalf("fleet member did not get a dedicated hostname: %v", reply)
	}
	bus.live = []LiveServer{heartbeat(instance.Name, fleet.Name, "", false, waiting, 0, 8)}
	live, err := s.liveServers(t.Context())
	must(t, err)
	must(t, s.assignTickets(t.Context(), live))
	if len(bus.events) != 1 || bus.events[0].Subject != assignmentSubject {
		t.Fatalf("expected one assignment event, got %v", bus.events)
	}
	var assignment v1.PlayerAssignmentEvent
	must(t, proto.Unmarshal(bus.events[0].Payload, &assignment))
	if assignment.ServerId != instance.Name || assignment.TicketId != queued.Msg.TicketId ||
		!slices.EqualFunc(assignment.Players, request.Players, func(a, b *v1.PlayerRef) bool { return a.Uuid == b.Uuid }) {
		t.Fatalf("incorrect assignment: %v", &assignment)
	}
	must(t, s.reconcileDemand(t.Context()))
	must(t, s.kube.Get(t.Context(), client.ObjectKeyFromObject(fleet), fleet))
	if _, found := fleet.Annotations[api.AnnotationFleetDemand]; found {
		t.Fatalf("fleet demand should clear, got %v", fleet.Annotations)
	}
}

func TestSharedStoreAssignAndEnqueueConcurrently(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		template, fleet := skywars()
		first, busA := testServiceWith(t, store, template, fleet)
		second, busB := testServiceWith(t, store, template.DeepCopy(), fleet.DeepCopy())
		enqueue := func(ctx context.Context, service *Service, player string) (string, error) {
			reply, err := service.Enqueue(ctx, connect.NewRequest(&v1.EnqueueRequest{
				GameType: "skywars", Players: []*v1.PlayerRef{{Uuid: player}},
			}))
			if err != nil {
				return "", err
			}
			return reply.Msg.TicketId, nil
		}
		ctx, cancel := context.WithTimeout(lobby(t), 10*time.Second)
		defer cancel()
		id, err := enqueue(ctx, first, ownerID)
		must(t, err)
		live := []LiveServer{heartbeat("game", fleet.Name, "", true, waiting, 0, 1)}

		start := make(chan struct{})
		results := make(chan error, 4)
		for _, service := range []*Service{first, second} {
			go func() {
				<-start
				results <- service.assignTickets(ctx, live)
			}()
			go func() {
				<-start
				_, err := enqueue(ctx, service, friendID)
				results <- err
			}()
		}
		close(start)
		for range 4 {
			must(t, <-results)
		}
		if sent := len(busA.events) + len(busB.events); sent != 1 {
			t.Fatalf("published %d assignments for one open seat", sent)
		}
		must(t, store.Read(ctx, func(tx transaction) error {
			assigned, err := matchTicketFor(tx, ownerID)
			if err != nil {
				return err
			}
			next, err := matchTicketFor(tx, friendID)
			if err != nil {
				return err
			}
			count, err := tx.matchTicketCount()
			if err != nil {
				return err
			}
			reservations, err := scan[seatReservation](tx, matchReservations, "game")
			if err != nil {
				return err
			}
			if count != 2 || len(reservations) != 1 || reservations[0].id != id ||
				assigned.id != id || assigned.value.Assignment == nil || next.id == "" || next.value.Assignment != nil {
				return fmt.Errorf("assignment or waiting ticket lost: assigned=%+v, waiting=%+v, reservations=%+v, count=%d",
					assigned, next, reservations, count)
			}
			return nil
		}))
		_, err = second.Dequeue(ctx, connect.NewRequest(&v1.DequeueRequest{PlayerUuid: friendID}))
		must(t, err)
		view, err := first.GetTicket(ctx, connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: friendID}))
		must(t, err)
		if view.Msg.TicketId != "" {
			t.Fatalf("dequeued player still has a ticket: %v", view.Msg)
		}
	})
}

func TestDequeueAndTicketTimeout(t *testing.T) {
	t.Parallel()
	now := time.Now()
	key := queueKey{game: "skywars", mode: "solo"}
	s, _ := testService(t)
	s.now = func() time.Time { return now }
	var second string
	must(t, s.store.WriteMatches(t.Context(), func(tx transaction) error {
		first, _, err := enqueueMatchTicket(tx, key, []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: friendID}}, now, time.Minute, queueOrdering{})
		if err != nil {
			return err
		}
		var pos int32
		second, pos, err = enqueueMatchTicket(tx, key, []*v1.PlayerRef{{Uuid: otherID}}, now, time.Minute, queueOrdering{})
		if err == nil && (pos != 2 || first == second) {
			t.Error("tickets have invalid IDs or priority")
		}
		return err
	}))
	_, err := s.Dequeue(lobby(t), connect.NewRequest(&v1.DequeueRequest{PlayerUuid: friendID}))
	must(t, err)
	ticketFor := func(player string) *v1.GetTicketResponse {
		t.Helper()
		reply, err := s.GetTicket(lobby(t), connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: player}))
		must(t, err)
		return reply.Msg
	}
	if active := ticketFor(ownerID); active.TicketId != "" {
		t.Fatal("canceling a party member left a partial ticket")
	}
	if active := ticketFor(otherID); active.TicketId != second || active.Position != 1 {
		t.Fatal("queue position did not advance")
	}
	now = now.Add(time.Minute)
	if active := ticketFor(otherID); active.TicketId != "" {
		t.Fatal("expired ticket still exists")
	}
}

func TestAdaptiveDispatchBudget(t *testing.T) {
	s := &Service{config: DefaultConfig()}
	for _, tc := range []struct{ backlog, want int }{
		{0, 64}, {12, 64}, {256, 64}, {257, 65}, {1024, 256}, {8750, 512},
	} {
		if got := s.dispatchBudget(tc.backlog); got != tc.want {
			t.Errorf("backlog %d: dispatch budget %d, want %d", tc.backlog, got, tc.want)
		}
	}
}

func TestDispatchRotatesQueuesAcrossBatches(t *testing.T) {
	for _, tc := range []struct {
		name        string
		base, limit int
		want        [][]string
	}{
		{"one ticket per pass", 1, 1, [][]string{{"a-first"}, {"b-first"}, {"a-second"}, {"b-second"}}},
		{"one turn per queue", 2, 2, [][]string{{"a-first", "b-first"}, {"a-second", "b-second"}}},
		{"spare turns go to queues with capacity", 6, 6, [][]string{{"a-first", "b-first", "a-second", "b-second"}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			stores(t, func(t *testing.T, store Store) {
				s, bus := testServiceWith(t, store)
				now := time.Now().UTC()
				s.now = func() time.Time { return now }
				s.config.DispatchBatchSize, s.config.DispatchMaxBatchSize = tc.base, tc.limit
				keys := []string{"0blocked", "a-first", "a-second", "b-first", "b-second"}
				players := map[string]string{}
				for i, id := range keys {
					mode := strings.Split(id, "-")[0]
					player := fmt.Sprintf("b112113e-fed1-4264-a7ce-%012d", i)
					players[id] = player
					key := queueKey{game: "skywars", mode: mode}
					must(t, s.store.WriteMatches(t.Context(), func(tx transaction) error {
						_, _, err := enqueueMatchTicket(tx, key, []*v1.PlayerRef{{Uuid: player}},
							now, s.config.TicketTimeout, queueOrdering{})
						return err
					}))
				}
				live := []LiveServer{
					heartbeat("server-a", "skywars-a", "", true, waiting, 0, 8),
					heartbeat("server-b", "skywars-b", "", true, waiting, 0, 8),
				}
				bus.locations = map[string]string{}
				for _, want := range tc.want {
					bus.events = nil
					must(t, s.assignTickets(t.Context(), live))
					var got []string
					for _, message := range bus.events {
						var assigned v1.PlayerAssignmentEvent
						must(t, proto.Unmarshal(message.Payload, &assigned))
						player := assigned.GetPlayers()[0].Uuid
						for _, id := range keys {
							if players[id] == player {
								got = append(got, id)
							}
						}
						bus.locations[player] = assigned.ServerId
					}
					if !slices.Equal(got, want) {
						t.Fatalf("dispatch = %v, want %v", got, want)
					}
					now = now.Add(time.Second)
				}
			})
		})
	}
}

func TestLegacyPartyChangesRespectMatchTickets(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		template, fleet := skywars()
		s, _ := testServiceWith(t, store, template, fleet)
		ctx := lobby(t)
		invite, err := s.InviteToParty(ctx, connect.NewRequest(&v1.InviteToPartyRequest{
			LeaderUuid: ownerID, Invitee: &v1.PlayerRef{Uuid: friendID},
		}))
		must(t, err)
		for _, player := range []string{ownerID, friendID} {
			_, err := s.Enqueue(ctx, connect.NewRequest(&v1.EnqueueRequest{GameType: "skywars", Players: []*v1.PlayerRef{{Uuid: player}}}))
			must(t, err)
		}
		_, err = s.AcceptPartyInvite(ctx, connect.NewRequest(&v1.AcceptPartyInviteRequest{PlayerUuid: friendID, PartyId: invite.Msg.Party.Id}))
		must(t, err)
		_, err = s.Enqueue(ctx, connect.NewRequest(&v1.EnqueueRequest{GameType: "skywars", Players: []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: friendID}}}))
		must(t, err)
		must(t, s.assignTickets(ctx, []LiveServer{heartbeat("game", fleet.Name, "", true, waiting, 0, 2)}))
		_, err = s.LeaveParty(ctx, connect.NewRequest(&v1.LeavePartyRequest{PlayerUuid: friendID}))
		code(t, err, connect.CodeFailedPrecondition)
	})
}
