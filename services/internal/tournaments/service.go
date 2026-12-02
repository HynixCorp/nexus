// Package tournaments schedules Nexus cups and timed network events.
package tournaments

import (
	"context"
	"errors"
	"maps"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const cupPrefix = "cup:"
const eventPrefix = "event:"
const pageSize = 24

var slug = regexp.MustCompile(`^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$`)

// Config controls tournament timing, limits and seasonal event policy.
type Config struct {
	ProvisionTimeout                             time.Duration
	JoinTimeout                                  time.Duration
	GameTimeout                                  time.Duration
	ReviewWindow                                 time.Duration
	MaxEventDuration                             time.Duration
	MaxEventXP                                   int
	CommunityPrizeCoins                          int64
	CommunityActive, CommunityDaily, FundedDaily int
	CupRetention, CupInactivity                  time.Duration
}

// DefaultConfig returns the network's tournament defaults.
func DefaultConfig() Config {
	return Config{
		ProvisionTimeout: 5 * time.Minute, JoinTimeout: 2 * time.Minute, GameTimeout: 3 * time.Hour,
		ReviewWindow: 30 * time.Second, MaxEventDuration: 7 * 24 * time.Hour, MaxEventXP: 2,
		CommunityPrizeCoins: 250, CommunityActive: 1, CommunityDaily: 2, FundedDaily: 4,
		CupRetention: 30 * 24 * time.Hour, CupInactivity: 7 * 24 * time.Hour,
	}
}

// Arena is one private server for one game within a best-of series.
type Arena struct {
	ID, Game, Mode string
	First, Second  []*v1.PlayerRef
	Featured       bool
}

// Dependencies joins the tournament engine to Nexus services.
type Dependencies struct {
	Roles              func(context.Context, string) ([]string, error)
	Supporter          func(context.Context, string) (string, error)
	Party              func(context.Context, string) (*v1.Party, error)
	Player             func(context.Context, string) (*v1.PlayerRef, error)
	Ratings            func(context.Context, string, string, []string, time.Time) (map[string]int32, error)
	ValidateLobby      func(context.Context, platform.Claims) bool
	OnLobby            func(platform.Claims, string) bool
	EnsureArena        func(context.Context, Arena) (bool, error)
	RetireArena        func(context.Context, string) error
	AdmitSpectator     func(context.Context, string, string) error
	LobbyServers       func() []string
	PlayerServer       func(string) string
	Publish            func(context.Context, string, []byte) error
	Announce           func(context.Context, string, string, string) error
	Granter            economy.Granter
	ValidatePrize      func([]string) bool
	CommunityPrizeCost func([]string) (int64, bool)
	LinkedPlayers      func(context.Context, string) ([]string, error)
	PublishVerified    func(context.Context, *v1.MatchResultEvent) error
	ValidateCatalog    func([]string) bool
}

// Service runs the tournament API and leader-owned workers.
type Service struct {
	db     Store
	config Config
	deps   Dependencies
	now    func() time.Time
}

// New constructs a tournament service.
func New(db Store, config Config, deps Dependencies) *Service {
	return &Service{db: db, config: config, deps: deps, now: time.Now}
}

func errRPC(code connect.Code, message string) error {
	return connect.NewError(code, errors.New(message))
}

func validID(id string) bool { return len(id) <= 28 && slug.MatchString(id) }

func validText(s string, max int) bool {
	return s != "" && utf8.ValidString(s) && utf8.RuneCountInString(s) <= max &&
		strings.IndexFunc(s, unicode.IsControl) < 0
}

func playerID(raw string) string {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return ""
	}
	return id.String()
}

func modeSize(game, mode string, size int32) bool {
	switch game {
	case "duels":
		return mode == "casual" && (size == 1 || size == 2)
	case "bridge", "bedwars":
		return mode == "solo" && size == 1 || mode == "doubles" && size == 2 || mode == "fours" && size == 4
	case "skywars":
		return (mode == "solo" || mode == "insane" || mode == "vault" || mode == "elytra-start") && size == 1 || mode == "doubles" && size == 2
	case "uhc":
		return (mode == "solo" || mode == "modern") && size == 1
	}
	return false
}

func (s *Service) validRules(r *v1.TournamentRules, staff bool) bool {
	if r == nil || !validText(r.Name, 64) || !modeSize(r.Game, r.Mode, r.TeamSize) || r.MaxEntries < 2 || r.MaxEntries > 32 ||
		r.BestOf < 1 || r.BestOf > 9 || r.BestOf%2 == 0 || r.Format < single || r.Format > roundRobin || !r.StartsAt.IsValid() ||
		!r.SignupOpensAt.IsValid() || !r.CheckInOpensAt.IsValid() {
		return false
	}
	open, check, start := r.SignupOpensAt.AsTime(), r.CheckInOpensAt.AsTime(), r.StartsAt.AsTime()
	if !open.Before(check) || !check.Before(start) || !start.After(s.now()) || start.Sub(open) > 90*24*time.Hour {
		return false
	}
	if r.Format == swiss && (r.SwissRounds < 1 || r.SwissRounds > min(8, r.MaxEntries-1)) ||
		r.Format != swiss && r.SwissRounds != 0 {
		return false
	}
	p := r.Prize
	if !staff && (r.Featured || p.GetCoins() != 0 || len(p.GetItemIds()) != 0) {
		return false
	}
	return p.GetCoins() >= 0 && p.GetCoins() <= 100_000 && len(p.GetItemIds()) <= 8 &&
		(len(p.GetItemIds()) == 0 || s.deps.ValidatePrize != nil && s.deps.ValidatePrize(p.ItemIds))
}

func phase(t *v1.Tournament, now time.Time) v1.TournamentStatus {
	if t.Status == running || t.Status == complete || t.Status == canceled {
		return t.Status
	}
	switch {
	case now.Before(t.Rules.SignupOpensAt.AsTime()):
		return v1.TournamentStatus_TOURNAMENT_STATUS_SCHEDULED
	case now.Before(t.Rules.CheckInOpensAt.AsTime()):
		return v1.TournamentStatus_TOURNAMENT_STATUS_SIGN_UP
	default:
		return v1.TournamentStatus_TOURNAMENT_STATUS_CHECK_IN
	}
}

func rosterIDs(c *cup) []string {
	ids := make([]string, 0)
	for _, e := range c.Tournament.Entries {
		if !e.CheckedIn {
			continue
		}
		for _, p := range e.Players {
			ids = append(ids, p.Uuid)
		}
	}
	return ids
}

func (s *Service) seed(ctx context.Context, c *cup) (map[string]int32, error) {
	rules := c.Tournament.Rules
	mode := "ranked"
	switch rules.Game {
	case "bridge":
		mode = rules.Mode + "-ranked"
	case "duels":
		// Both arena sizes use the existing Duels rating queue.
	default:
		return nil, nil
	}
	if s.deps.Ratings == nil {
		return nil, nil
	}
	return s.deps.Ratings(ctx, rules.Game, mode, rosterIDs(c), rules.StartsAt.AsTime())
}

func (s *Service) readCup(ctx context.Context, id string) (cup, error) {
	var empty cup
	if !validID(id) {
		return empty, errRPC(connect.CodeInvalidArgument, "invalid tournament ID")
	}
	c, err := read[cup](ctx, s.db, cupPrefix+id)
	if err == nil && c.Tournament == nil {
		err = errRPC(connect.CodeNotFound, "tournament not found")
	}
	return c, err
}

func (s *Service) editCup(ctx context.Context, id string, apply func(*cup) error) error {
	if !validID(id) {
		return errRPC(connect.CodeInvalidArgument, "invalid tournament ID")
	}
	return edit(ctx, s.db, cupPrefix+id, func(c *cup, found bool) error {
		if !found || c.Tournament == nil {
			return errRPC(connect.CodeNotFound, "tournament not found")
		}
		return apply(c)
	})
}

func missingMatch() error { return errRPC(connect.CodeNotFound, "match not found") }

func (s *Service) enter(ctx context.Context, id, player string, party bool) (*v1.TournamentEntry, error) {
	var players []*v1.PlayerRef
	if party {
		p, err := s.deps.Party(ctx, player)
		if err != nil {
			return nil, err
		}
		if p.GetLeader().GetUuid() != player {
			return nil, errRPC(connect.CodeFailedPrecondition, "the party leader must enter the team")
		}
		players = p.GetMembers()
	} else {
		p, err := s.deps.Player(ctx, player)
		if err != nil {
			return nil, err
		}
		players = []*v1.PlayerRef{p}
	}
	var entry *v1.TournamentEntry
	err := s.editCup(ctx, id, func(c *cup) error {
		t := c.Tournament
		if phase(t, s.now()) != v1.TournamentStatus_TOURNAMENT_STATUS_SIGN_UP {
			return errRPC(connect.CodeFailedPrecondition, "sign-ups are closed")
		}
		if len(players) != int(t.Rules.TeamSize) {
			return errRPC(connect.CodeFailedPrecondition, "the entry must match the tournament team size")
		}
		if player == c.Host || slices.Contains(c.Administrators, player) {
			return errRPC(connect.CodePermissionDenied, "cup organizers cannot enter their own tournament")
		}
		if existing := c.member(player); existing != nil {
			entry = existing
			return nil
		}
		if len(t.Entries) >= int(t.Rules.MaxEntries) {
			return errRPC(connect.CodeResourceExhausted, "the tournament is full")
		}
		seen := make(map[string]bool, len(players))
		for _, p := range players {
			if playerID(p.GetUuid()) != p.GetUuid() || p.GetUuid() == "" || seen[p.Uuid] || c.member(p.Uuid) != nil {
				return errRPC(connect.CodeFailedPrecondition, "the roster contains an invalid or already registered player")
			}
			if p.Uuid == c.Host || slices.Contains(c.Administrators, p.Uuid) {
				return errRPC(connect.CodePermissionDenied, "cup organizers cannot enter their own tournament")
			}
			seen[p.Uuid] = true
		}
		entry = &v1.TournamentEntry{Id: player, Players: players}
		t.Entries = append(t.Entries, entry)
		return nil
	})
	return entry, err
}

func (s *Service) checkIn(ctx context.Context, id, player string) (*v1.TournamentEntry, error) {
	var entry *v1.TournamentEntry
	err := s.editCup(ctx, id, func(c *cup) error {
		if phase(c.Tournament, s.now()) != v1.TournamentStatus_TOURNAMENT_STATUS_CHECK_IN || !s.now().Before(c.Tournament.Rules.StartsAt.AsTime()) {
			return errRPC(connect.CodeFailedPrecondition, "the check-in window is closed")
		}
		entry = c.member(player)
		if entry == nil {
			return errRPC(connect.CodeFailedPrecondition, "you are not entered")
		}
		if entry.Id != player {
			return errRPC(connect.CodePermissionDenied, "the entry captain checks in the team")
		}
		for _, p := range entry.Players {
			if p.Uuid == c.Host || slices.Contains(c.Administrators, p.Uuid) {
				return errRPC(connect.CodePermissionDenied, "cup organizers cannot enter their own tournament")
			}
		}
		entry.CheckedIn = true
		return nil
	})
	return entry, err
}

func (c *cup) closeSeries(m *v1.TournamentMatch, winner, reason string, until time.Time) {
	g := c.Games[m.Id]
	c.retire(g)
	m.Status, m.WinnerEntryId, m.Resolution = finished, winner, reason
	m.JoinDeadline = nil
	g.ReviewUntil = until
	m.ReviewUntil = nil
	if !until.IsZero() && (reason == "verified" || reason == "no-show") {
		m.ReviewUntil = stamp(until)
	}
}

func (c *cup) retire(g *series) {
	if g.Server == "" {
		return
	}
	c.Outbox = append(c.Outbox, delivery{Kind: "retire", Server: g.Server})
	g.Server = ""
}

func (c *cup) advanceGame(m *v1.TournamentMatch, winner string, now time.Time, review time.Duration) {
	g := c.Games[m.Id]
	if winner == m.FirstEntryId {
		m.FirstWins++
	} else {
		m.SecondWins++
	}
	if max(m.FirstWins, m.SecondWins) > c.Tournament.Rules.BestOf/2 {
		c.closeSeries(m, winner, "verified", now.Add(review))
		return
	}
	c.retire(g)
	*g = series{Leg: g.Leg + 1, Requested: now}
	m.Status, m.JoinDeadline = preparing, nil
}

func (c *cup) playerIDs(m *v1.TournamentMatch) []string {
	a, b := c.roster(m)
	ids := make([]string, 0, len(a)+len(b))
	for _, side := range [][]*v1.PlayerRef{a, b} {
		for _, p := range side {
			ids = append(ids, p.Uuid)
		}
	}
	return ids
}

func allPlayers(server string, location func(string) string, roster []*v1.PlayerRef) bool {
	return len(roster) != 0 && location != nil && !slices.ContainsFunc(roster, func(p *v1.PlayerRef) bool {
		return location(p.Uuid) != server
	})
}

func winnerFromResult(c *cup, m *v1.TournamentMatch, result *v1.MatchResult) string {
	ids := c.playerIDs(m)
	participants := make(map[string]bool, len(ids))
	for _, id := range ids {
		participants[id] = true
	}
	if len(result.Participants) != len(participants) {
		return ""
	}
	for _, p := range result.Participants {
		if !participants[p.GetUuid()] {
			return ""
		}
		delete(participants, p.Uuid)
	}
	a, b := c.roster(m)
	for i, team := range [][]*v1.PlayerRef{a, b} {
		// Certain team modes report only surviving winners.
		members := make(map[string]bool, len(team))
		for _, p := range team {
			members[p.Uuid] = true
		}
		if len(result.Winners) > 0 && !slices.ContainsFunc(result.Winners, func(p *v1.PlayerRef) bool {
			return !members[p.GetUuid()]
		}) {
			return []string{m.FirstEntryId, m.SecondEntryId}[i]
		}
	}
	return ""
}

func stamp(t time.Time) *timestamppb.Timestamp { return timestamppb.New(t.UTC()) }

func prizeIDs(prize *v1.TournamentPrize) []string {
	unique := make(map[string]bool)
	for _, id := range prize.GetItemIds() {
		unique[id] = true
	}
	return slices.Sorted(maps.Keys(unique))
}
