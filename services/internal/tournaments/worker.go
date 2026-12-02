package tournaments

import (
	"context"
	"fmt"
	"log/slog"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"google.golang.org/protobuf/proto"
)

var serverPattern = regexp.MustCompile(`^cup-(.+)-([0-9]+-[0-9]+)-([0-9]+)$`)

type delivery struct {
	Kind, Server, Match, Player string
	Round, Leg                  int32
}

func serverID(c cup, m *v1.TournamentMatch, g *series) string {
	return fmt.Sprintf("cup-%s-%s-%d", c.Tournament.Id, m.Id, g.Leg)
}

func publish(ctx context.Context, send func(context.Context, string, []byte) error, subject string, event proto.Message) error {
	payload, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	return send(ctx, subject, payload)
}

// ApplyVerified consumes only signed results delivered by matchresult.Run.
// Arena identity ties one verified game to one leg, so retries remain harmless.
func (s *Service) ApplyVerified(ctx context.Context, event *v1.MatchResultEvent) error {
	if err := s.progressGoals(ctx, event); err != nil {
		return err
	}
	parts := serverPattern.FindStringSubmatch(event.GetServerId())
	if parts == nil || !validID(parts[1]) {
		return nil
	}
	result := event.GetResult()
	if result.GetResultId() == "" || !event.GetAt().IsValid() {
		return matchresult.ErrInvalid
	}
	return edit(ctx, s.db, cupPrefix+parts[1], func(c *cup, found bool) error {
		if !found {
			return errSkipDocument
		}
		m, g := c.match(parts[2]), c.Games[parts[2]]
		if m == nil || m.Status != ready || g.Server != event.ServerId ||
			result.GameType != c.Tournament.Rules.Game || result.Mode != c.Tournament.Rules.Mode ||
			event.At.AsTime().Before(g.Ready) {
			return nil
		}
		now := s.now().UTC()
		winner := winnerFromResult(c, m, result)
		if winner == "" {
			m.Status, m.JoinDeadline = disputed, nil
			g.DisputeReason = "verified result did not identify one winner from the assigned roster"
			c.retire(g)
			return nil
		}
		c.advanceGame(m, winner, now, s.config.ReviewWindow)
		return nil
	})
}

// Run advances deadlines, allocates arenas and delivers committed outbox work.
func (s *Service) Run(ctx context.Context, log *slog.Logger) error {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := s.walk(ctx, cupPrefix, func(key string) error {
			attempt, cancel := context.WithTimeout(ctx, 15*time.Second)
			defer cancel()
			return s.tickCup(attempt, key, log)
		}, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "tournament scan will retry", "error", err)
		}
		if err := s.tickEvents(ctx, log); err != nil && ctx.Err() == nil {
			log.WarnContext(ctx, "seasonal event scan will retry", "error", err)
		}
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		}
	}
	return nil
}

func (s *Service) walk(ctx context.Context, prefix string, apply func(string) error, log *slog.Logger) error {
	after := prefix
	for ctx.Err() == nil {
		keys, err := s.db.list(ctx, prefix, after, pageSize)
		if err != nil {
			return err
		}
		for _, key := range keys {
			if err := apply(key); err != nil {
				if log == nil {
					return err
				}
				log.WarnContext(ctx, "scheduled work will retry", "key", key, "error", err)
			}
		}
		if len(keys) < pageSize {
			return nil
		}
		after = keys[len(keys)-1]
	}
	return ctx.Err()
}

func (s *Service) tickCup(ctx context.Context, key string, log *slog.Logger) error {
	c, err := read[cup](ctx, s.db, key)
	if err != nil {
		return err
	}
	now := s.now().UTC()
	t := c.Tournament
	switch t.Status {
	case complete, canceled:
		if len(c.Outbox) == 0 {
			return nil
		}
	case running:
		if err := edit(ctx, s.db, key, func(current *cup, _ bool) error {
			current.advance(now)
			return nil
		}); err != nil {
			return err
		}
	default:
		if t.Rules.StartsAt.AsTime().After(now) {
			return nil
		}
		ratings, err := s.seed(ctx, &c)
		if err != nil {
			return err
		}
		if err := edit(ctx, s.db, key, func(current *cup, _ bool) error {
			if current.Tournament.Status != running && current.Tournament.Status != complete && current.Tournament.Status != canceled {
				current.start(ratings, now)
			}
			return nil
		}); err != nil {
			return err
		}
	}
	c, err = read[cup](ctx, s.db, key)
	if err != nil {
		return err
	}
	for _, m := range c.Tournament.Matches {
		if m.Round != c.Round {
			continue
		}
		var err error
		switch m.Status {
		case preparing:
			err = s.prepare(ctx, key, c, m, now)
		case ready:
			err = s.observe(ctx, key, c, m, now)
		}
		if err != nil {
			log.WarnContext(ctx, "match work will retry", "cup", c.Tournament.Id, "match", m.Id, "error", err)
		}
	}
	return s.dispatch(ctx, key, log)
}

func (s *Service) prepare(ctx context.Context, key string, c cup, m *v1.TournamentMatch, now time.Time) error {
	g := c.Games[m.Id]
	id := serverID(c, m, g)
	if g.Server == "" {
		// Record the desired id before the external side effect. A restarted
		// worker ensures the same server instead of starting a second arena.
		if err := edit(ctx, s.db, key, func(current *cup, _ bool) error {
			current.Games[m.Id].Server = id
			return nil
		}); err != nil {
			return err
		}
	}
	if !now.Before(g.Requested.Add(s.config.ProvisionTimeout)) {
		return edit(ctx, s.db, key, func(current *cup, _ bool) error {
			cm, cg := current.match(m.Id), current.Games[m.Id]
			if cm.Status == preparing && cg.Server == id {
				cm.Status, cg.DisputeReason = disputed, "arena provisioning timed out"
				current.retire(cg)
			}
			return nil
		})
	}
	a, b := c.roster(m)
	rules := c.Tournament.Rules
	open, err := s.deps.EnsureArena(ctx, Arena{id, rules.Game, rules.Mode, a, b, rules.Featured})
	if err != nil || !open {
		return err
	}
	return edit(ctx, s.db, key, func(current *cup, _ bool) error {
		cm, cg := current.match(m.Id), current.Games[m.Id]
		if cm.Status != preparing || cg.Server != id {
			return nil
		}
		cm.Status, cg.Ready = ready, s.now().UTC()
		cm.JoinDeadline = stamp(cg.Ready.Add(s.config.JoinTimeout))
		current.Outbox = append(current.Outbox, delivery{Kind: "ready", Match: m.Id, Leg: g.Leg, Server: id})
		return nil
	})
}

func (s *Service) observe(ctx context.Context, key string, c cup, m *v1.TournamentMatch, now time.Time) error {
	g := c.Games[m.Id]
	a, b := c.roster(m)
	firstPresent, secondPresent := allPlayers(g.Server, s.deps.PlayerServer, a), allPlayers(g.Server, s.deps.PlayerServer, b)
	if g.Arrived.IsZero() && firstPresent && secondPresent {
		return edit(ctx, s.db, key, func(current *cup, _ bool) error {
			if cg := current.Games[m.Id]; current.match(m.Id).Status == ready && cg.Server == g.Server && cg.Arrived.IsZero() {
				cg.Arrived = now
			}
			return nil
		})
	}
	if g.Arrived.IsZero() && now.Before(m.JoinDeadline.AsTime()) {
		// Auto-route once via the outbox, then retry missing player connections
		// when they click Join. Never transfer unrelated players from other games.
		return nil
	}
	if !g.Arrived.IsZero() && now.Before(g.Arrived.Add(s.config.GameTimeout)) {
		return nil
	}
	return edit(ctx, s.db, key, func(current *cup, _ bool) error {
		cm, cg := current.match(m.Id), current.Games[m.Id]
		if cm.Status != ready || cg.Server != g.Server {
			return nil
		}
		if !cg.Arrived.IsZero() {
			cm.Status, cm.JoinDeadline, cg.DisputeReason = disputed, nil, "no verified result arrived before the game deadline"
			current.retire(cg)
			return nil
		}
		var winner string
		switch {
		case firstPresent:
			winner = cm.FirstEntryId
		case secondPresent:
			winner = cm.SecondEntryId
		}
		current.closeSeries(cm, winner, "no-show", now.Add(s.config.ReviewWindow))
		return nil
	})
}

func joinCommand(tournament, match string, spectator bool) string {
	command := "/lobby tournaments join " + tournament + " " + match
	if spectator {
		return command + " spectate"
	}
	return command
}

func (s *Service) assign(ctx context.Context, c cup, m *v1.TournamentMatch, g *series, side int, roster, players []*v1.PlayerRef, explicit bool) error {
	ticket := g.Server + "-" + strconv.Itoa(side+1)
	event := &v1.PlayerAssignmentEvent{ServerId: g.Server, TicketId: ticket, Players: players}
	if explicit {
		// A fresh manual action may supersede an earlier, completed transfer.
		event.TicketId = ""
	}
	if len(roster) != 0 {
		event.Match = &v1.MatchAssignment{ServerId: g.Server, TicketId: ticket, GameType: c.Tournament.Rules.Game,
			Mode: c.Tournament.Rules.Mode, Party: roster}
	}
	return publish(ctx, s.deps.Publish, "nexus.player.assign", event)
}

func (s *Service) dispatch(ctx context.Context, key string, log *slog.Logger) error {
	c, err := read[cup](ctx, s.db, key)
	if err != nil {
		return err
	}
	for _, task := range c.Outbox {
		if err := s.deliver(ctx, c, task); err != nil {
			log.WarnContext(ctx, "tournament delivery will retry", "cup", c.Tournament.Id, "kind", task.Kind, "error", err)
			continue
		}
		if err := edit(ctx, s.db, key, func(current *cup, _ bool) error {
			for i, item := range current.Outbox {
				if item == task {
					current.Outbox = append(current.Outbox[:i], current.Outbox[i+1:]...)
					break
				}
			}
			return nil
		}); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) deliver(ctx context.Context, c cup, task delivery) error {
	t := c.Tournament
	switch task.Kind {
	case "round":
		return publish(ctx, s.deps.Publish, "nexus.tournament.round.start",
			&v1.TournamentRoundStartedEvent{TournamentId: t.Id, Name: t.Rules.Name, Round: task.Round})
	case "retire":
		return s.deps.RetireArena(ctx, task.Server)
	case "prize":
		return s.deps.Granter.Grant(ctx, economy.GrantRequest{Source: "tournament", IdempotencyKey: t.Id + ":" + task.Player,
			PlayerUUID: task.Player, Reason: "Tournament champion", Coins: t.Rules.Prize.Coins, ItemIDs: prizeIDs(t.Rules.Prize)})
	case "ready":
		m, g := c.match(task.Match), c.Games[task.Match]
		if m.Status != ready || g.Server != task.Server {
			return nil
		}
		command := joinCommand(t.Id, m.Id, false)
		a, b := c.roster(m)
		var lobbies []string
		if s.deps.LobbyServers != nil {
			lobbies = s.deps.LobbyServers()
		}
		for i, team := range [][]*v1.PlayerRef{a, b} {
			var transferring []*v1.PlayerRef
			for _, p := range team {
				if slices.Contains(lobbies, s.deps.PlayerServer(p.Uuid)) {
					transferring = append(transferring, p)
				}
			}
			if len(transferring) == 0 {
				continue
			}
			if err := s.assign(ctx, c, m, g, i, team, transferring, false); err != nil {
				return err
			}
		}
		if err := publish(ctx, s.deps.Publish, "nexus.tournament.match.ready", &v1.TournamentMatchReadyEvent{
			TournamentId: t.Id, MatchId: m.Id, Name: t.Rules.Name, Featured: t.Rules.Featured, JoinCommand: command, GameNumber: g.Leg,
		}); err != nil {
			return err
		}
		text := fmt.Sprintf("<gold>%s</gold> · Round %d · Game %d · <click:run_command:'%s'><aqua>Join match</aqua></click>",
			escape(t.Rules.Name), m.Round, g.Leg, command)
		if err := publish(ctx, s.deps.Publish, "nexus.player.message",
			&v1.PlayerMessageEvent{PlayerUuids: c.playerIDs(m), Minimessage: text}); err != nil {
			return err
		}
		if t.Rules.Featured && len(lobbies) != 0 {
			line := fmt.Sprintf("<gold>%s</gold> · Round %d · Game %d · <click:run_command:'%s'><aqua>Spectate</aqua></click>",
				escape(t.Rules.Name), m.Round, g.Leg, joinCommand(t.Id, m.Id, true))
			if err := publish(ctx, s.deps.Publish, "nexus.broadcast", &v1.BroadcastEvent{ServerIds: lobbies, Minimessage: line}); err != nil {
				return err
			}
		}
		if t.Rules.Featured && s.deps.Announce != nil {
			return s.deps.Announce(ctx, task.Server, t.Rules.Name,
				fmt.Sprintf("Round %d, game %d is ready. Spectate from the Nexus lobby with `%s`.", m.Round, g.Leg, joinCommand(t.Id, m.Id, true)))
		}
	}
	return nil
}

func escape(text string) string { return strings.NewReplacer("\\", "\\\\", "<", "\\<").Replace(text) }
