package growth

import (
	"context"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nats.go/jetstream"
	"google.golang.org/protobuf/proto"
)

const presenceKey = "presence:"
const presenceTTL = 60 * time.Second

type presence struct {
	Session, Server, Game string
	Updated               time.Time
}

func (s *Service) observePresence(ctx context.Context, player string, location *v1.PlayerLocation, at time.Time) error {
	if playerID(player) != player || at.IsZero() || at.After(s.now().Add(2*time.Minute)) {
		return nil
	}
	key := presenceKey + player
	game := ""
	if location != nil && s.deps.GameType != nil && location.GetServerId() != "" {
		game = s.deps.GameType(location.GetServerId())
		if !label.MatchString(game) {
			game = ""
		}
	}
	err := s.db.update(ctx, key, func(tx transaction) error {
		previous, err := read[presence](tx, key)
		if err != nil || !at.After(previous.Updated) {
			return err
		}
		if location == nil {
			if previous.Session == "" {
				return nil
			}
			return closePresence(tx, key, player, previous, at)
		}
		if at.Before(s.now().Add(-presenceTTL)) {
			return nil
		}
		session := playerID(location.GetSessionId())
		if session == "" || location.GetPlayer().GetUuid() != player {
			return nil
		}
		started := location.GetSessionStartedAt().AsTime()
		if started.After(at) || started.Before(at.AddDate(0, 0, -7)) {
			started = at
		}
		if previous.Session != "" && previous.Session != session {
			if err := closePresence(tx, key, player, previous, minTime(started, at)); err != nil {
				return err
			}
		} else if previous.Game != "" {
			if err := recordPlaytime(tx, player, previous, at); err != nil {
				return err
			}
		}
		// A steady session creates at most one activity fact per UTC day.
		if previous.Session != session || date(previous.Updated) != date(at) {
			if err := tx.record(event{ID: "activity:" + player + ":" + date(at), Kind: "activity", Player: player, At: at}); err != nil {
				return err
			}
		}
		if game == "" && previous.Session == session && previous.Server == location.GetServerId() {
			game = previous.Game
		}
		if previous.Session != session {
			if err := tx.record(event{ID: "session-start:" + session, Kind: "session_start", Player: player, At: started}); err != nil {
				return err
			}
		}
		if game != "" && (previous.Session != session || previous.Server != location.GetServerId() || previous.Game == "") {
			id := "game-join:" + session + ":" + hash(at.UTC().Format(time.RFC3339Nano))
			if err := tx.record(event{ID: id, Kind: "game_join", Player: player, Game: game, At: at}); err != nil {
				return err
			}
		}
		return tx.put(key, presence{Session: session, Server: location.GetServerId(), Game: game, Updated: at})
	})
	if err != nil || location == nil {
		return err
	}
	return s.remind(ctx, player, s.now())
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

func closePresence(tx transaction, key, player string, old presence, at time.Time) error {
	at = minTime(at, old.Updated.Add(presenceTTL))
	if at.Before(old.Updated) {
		at = old.Updated
	}
	if err := recordPlaytime(tx, player, old, at); err != nil {
		return err
	}
	if err := tx.record(event{ID: "session-end:" + old.Session, Kind: "session_end", Player: player, At: at}); err != nil {
		return err
	}
	return tx.remove(key)
}

func recordPlaytime(tx transaction, player string, old presence, at time.Time) error {
	if old.Game == "" || !at.After(old.Updated) {
		return nil
	}
	end := minTime(at, old.Updated.Add(presenceTTL))
	for start := old.Updated; start.Before(end); {
		until := minTime(end, day(start).AddDate(0, 0, 1))
		seconds := until.Unix() - start.Unix()
		id := "playtime:" + old.Session + ":" + hash(start.UTC().Format(time.RFC3339Nano)+":"+until.UTC().Format(time.RFC3339Nano))
		if seconds > 0 {
			if err := tx.record(event{ID: id, Kind: "playtime", Player: player, Game: old.Game, At: start, Seconds: seconds}); err != nil {
				return err
			}
		}
		start = until
	}
	return nil
}

func (s *Service) expirePresence(ctx context.Context, key string) error {
	return s.db.update(ctx, key, func(tx transaction) error {
		old, err := read[presence](tx, key)
		if err != nil || old.Session == "" || old.Updated.Add(presenceTTL).After(s.now()) {
			return err
		}
		// Without a disconnect, the last heartbeat is the last verified activity.
		return closePresence(tx, key, key[len(presenceKey):], old, old.Updated)
	})
}

// RunPresence projects trusted proxy KV mutations into growth activity and playtime.
func (s *Service) RunPresence(ctx context.Context, conn *nats.Conn) error {
	js, err := jetstream.New(conn)
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		if err := s.watchPresence(ctx, js); err != nil && ctx.Err() == nil {
			s.log.WarnContext(ctx, "growth presence watch will retry", "error", err)
		}
		if !pause(ctx, time.Second) {
			break
		}
	}
	return nil
}

func (s *Service) watchPresence(ctx context.Context, js jetstream.JetStream) error {
	bucket, err := js.KeyValue(ctx, "nexus_players")
	if err != nil {
		return err
	}
	watcher, err := bucket.WatchAll(ctx)
	if err != nil {
		return err
	}
	defer watcher.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case entry, ok := <-watcher.Updates():
			if !ok {
				return nats.ErrDisconnected
			}
			if entry == nil {
				continue
			}
			var location *v1.PlayerLocation
			if entry.Operation() == jetstream.KeyValuePut {
				location = new(v1.PlayerLocation)
				if proto.Unmarshal(entry.Value(), location) != nil {
					continue
				}
			}
			for ctx.Err() == nil {
				call, cancel := context.WithTimeout(ctx, 5*time.Second)
				err := s.observePresence(call, entry.Key(), location, entry.Created())
				cancel()
				if err == nil || !pause(ctx, time.Second) {
					break
				}
				s.log.WarnContext(ctx, "growth presence update will retry", "error", err)
			}
		}
	}
}
