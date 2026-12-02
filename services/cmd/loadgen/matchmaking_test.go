package main

import "testing"

func TestRosterMix(t *testing.T) {
	for _, count := range []int{16, 64, 1000, 5000, 20000} {
		mix := rosterMix(count)
		seen := make(map[string]bool)
		ranked := 0
		for _, ticket := range mix {
			size := len(ticket.players)
			if ticket.queue == queues[2] && size != 4 || ticket.queue != queues[2] && size != 1 {
				t.Fatalf("unexpected roster size %d for %v", size, ticket.queue)
			}
			if ticket.queue == queues[1] {
				ranked++
			}
			for _, player := range ticket.players {
				if seen[player.Uuid] {
					t.Fatalf("player %s is in multiple tickets", player.Uuid)
				}
				seen[player.Uuid] = true
			}
		}
		if len(seen) != count || len(mix) > 10000 || ranked%2 != 0 {
			t.Fatalf("target %d: got %d players, %d tickets and %d ranked players", count, len(seen), len(mix), ranked)
		}
	}
}
