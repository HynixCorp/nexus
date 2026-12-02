package controlplane

import (
	"context"
	"crypto/ed25519"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
)

type matchPresence struct {
	server     string
	start, end time.Time
}

func (b *NATSBus) publishVerifiedMatch(ctx context.Context, key ed25519.PrivateKey, event *v1.MatchResultEvent) error {
	return matchresult.Publish(ctx, b.js, key, event)
}

// closeMatchPresence records the observed interval before a proxy switches
// backend or disconnects. Caller holds the location view's lock.
func (b *NATSBus) closeMatchPresence(player string, until time.Time) {
	old, found := b.players[player]
	if !found {
		return
	}
	end := old.expires
	if until.Before(end) {
		end = until
	}
	if !end.Before(old.since) {
		b.matchHistory[player] = append(b.matchHistory[player], matchPresence{old.serverID, old.since, end})
	}
}

func (b *NATSBus) resetPlayerView() {
	for player, old := range b.players {
		b.closeMatchPresence(player, old.expires.Add(-playerTTL))
	}
	clear(b.players)
}

func (b *NATSBus) pruneMatchPresence(now time.Time) {
	cutoff := now.Add(-matchresult.MaxDuration - matchresult.MaxAge)
	for player, history := range b.matchHistory {
		history = slices.DeleteFunc(history, func(interval matchPresence) bool { return interval.end.Before(cutoff) })
		if len(history) == 0 {
			delete(b.matchHistory, player)
		} else {
			b.matchHistory[player] = history
		}
	}
}

func (b *NATSBus) matchParticipantsPresent(server string, players map[string]bool, start, end time.Time) (present, ready bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.playerSync.Load() || !b.conn.IsConnected() {
		return false, false
	}
	if start.After(end) {
		return false, true
	}
	overlaps := func(interval matchPresence) bool {
		return interval.server == server && !interval.start.After(end) && !interval.end.Before(start)
	}
	for player := range players {
		current := b.players[player]
		if overlaps(matchPresence{current.serverID, current.since, current.expires}) ||
			slices.ContainsFunc(b.matchHistory[player], overlaps) {
			continue
		}
		return false, true
	}
	return true, true
}
