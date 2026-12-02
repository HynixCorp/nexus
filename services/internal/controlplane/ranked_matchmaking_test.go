package controlplane

import (
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func TestRankedWindow(t *testing.T) {
	window := RankedWindow{Initial: 100, Step: 50, Maximum: 250, Every: 15 * time.Second}
	for _, tc := range []struct {
		wait time.Duration
		want int64
	}{
		{-time.Minute, 100},
		{0, 100},
		{14 * time.Second, 100},
		{15 * time.Second, 150},
		{45 * time.Second, 250},
		{time.Hour, 250},
	} {
		if got := window.at(tc.wait); got != tc.want {
			t.Errorf("window at %s = %d, want %d", tc.wait, got, tc.want)
		}
	}
}

func TestRankedMatchmaking(t *testing.T) {
	now := time.Now()
	lifetime := 5 * time.Minute
	key := queueKey{game: "skywars", mode: "ranked"}
	first := &ticket{id: "first", key: key, expires: now.Add(lifetime), players: []*v1.PlayerRef{{Uuid: ownerID}}}
	second := &ticket{id: "second", key: key, expires: now.Add(lifetime), players: []*v1.PlayerRef{{Uuid: friendID}}}
	m := newMatchmaker(15 * time.Second)
	m.waiting = []*ticket{first, second}
	m.byPlayer[ownerID], m.byPlayer[friendID] = first, second
	live := []LiveServer{
		heartbeat("game", key.fleet(), "east", true, waiting, 0, 2),
		heartbeat("second-game", key.fleet(), "west", true, waiting, 0, 2),
	}
	second.key.region = "west"
	ranked := rankedCandidates{
		config:   &rankedMatchmaking{window: RankedWindow{Initial: 100, Step: 50, Maximum: 600, Every: 15 * time.Second}},
		lifetime: lifetime,
		byQueue:  map[queueKey]map[string]int32{key: {ownerID: 1250, friendID: 1450}},
	}
	location := func(string) string { return "" }
	if assigned := m.claim(first, ranked.filter(m, first, live, now), now, location); assigned != nil {
		t.Fatal("ranked ticket left the queue without a compatible opponent")
	}
	widened := now.Add(30 * time.Second)
	one := m.claim(first, ranked.filter(m, first, live, widened), widened, location)
	if one.GetServerId() != "game" {
		t.Fatalf("expected a match after widening, got %v", one)
	}
	two := m.claim(second, ranked.filter(m, second, live, widened), widened, location)
	if two.GetServerId() != one.GetServerId() {
		t.Fatalf("compatible opponents went to separate servers: %v, %v", one, two)
	}
	casual := &ticket{key: queueKey{game: "skywars", mode: "solo"}}
	ranked.byQueue = nil
	if got := ranked.filter(m, casual, live, now); len(got) != len(live) {
		t.Fatal("rating outage filtered casual capacity")
	}
}

func TestRankedUnmetDemand(t *testing.T) {
	now := time.Now()
	lifetime := 5 * time.Minute
	key := queueKey{game: "duels", mode: "ranked"}
	first := &ticket{id: "first", key: key, expires: now.Add(lifetime), players: []*v1.PlayerRef{{Uuid: ownerID}}}
	second := &ticket{id: "second", key: key, expires: now.Add(lifetime), players: []*v1.PlayerRef{{Uuid: friendID}}}
	m := newMatchmaker(15 * time.Second)
	m.waiting = []*ticket{first, second}
	m.byPlayer[ownerID], m.byPlayer[friendID] = first, second
	server := heartbeat("duel", key.fleet(), "", true, waiting, 1, 7)
	server.Event.GameType = "duels"
	server.Event.Heartbeat.Players[0].Uuid = otherID
	live := []LiveServer{server}
	ranked := rankedCandidates{
		config:   &rankedMatchmaking{window: RankedWindow{Initial: 100, Step: 50, Maximum: 600, Every: 15 * time.Second}},
		lifetime: lifetime,
		byQueue:  map[queueKey]map[string]int32{key: {ownerID: 1200, friendID: 1250, otherID: 2100}},
	}
	capacities := map[string]int{key.fleet(): 8}
	if unmet := m.unmet(live, now, ranked, capacities); len(unmet[key.fleet()]) != 2 {
		t.Fatalf("capacity with an incompatible roster met ranked demand: %v", unmet)
	}
	ranked.byQueue[key][otherID] = 1230
	if unmet := m.unmet(live, now, ranked, capacities); len(unmet) != 0 {
		t.Fatalf("compatible server should meet ranked demand: %v", unmet)
	}
	second.players = append(second.players, &v1.PlayerRef{Uuid: otherID})
	if unmet := m.unmet(nil, now, ranked, capacities); len(unmet) != 0 {
		t.Fatalf("duels tickets of different team sizes should wait for opponents: %v", unmet)
	}
}

func TestRankedOpponentsAreCheckedPerArenaCapacity(t *testing.T) {
	now := time.Now()
	key := queueKey{game: "skywars", mode: "ranked"}
	first := &ticket{key: key, expires: now.Add(time.Minute), players: []*v1.PlayerRef{{Uuid: ownerID}}}
	second := &ticket{key: key, expires: first.expires, players: []*v1.PlayerRef{{Uuid: friendID}, {Uuid: otherID}}}
	m := newMatchmaker(time.Second)
	m.waiting = []*ticket{first, second}
	ranked := rankedCandidates{
		config:   &rankedMatchmaking{window: RankedWindow{Initial: 100, Maximum: 100, Every: time.Second}},
		lifetime: time.Minute,
		byQueue:  map[queueKey]map[string]int32{key: {ownerID: 1200, friendID: 1200, otherID: 1200}},
	}
	live := []LiveServer{
		heartbeat("too-small", key.fleet(), "", true, waiting, 0, 2),
		heartbeat("big", key.fleet(), "", true, waiting, 0, 3),
		heartbeat("also-big", key.fleet(), "", true, waiting, 0, 3),
	}
	got := ranked.filter(m, first, live, now)
	if len(got) != 2 || got[0].Event.ServerId != "big" || got[1].Event.ServerId != "also-big" {
		t.Fatalf("eligible ranked arenas = %v", got)
	}
}
