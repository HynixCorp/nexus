package tournaments

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
)

func eachStore(t *testing.T, run func(*testing.T, Store)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if url == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		parent, err := pgxpool.New(t.Context(), url)
		require.NoError(t, err)
		t.Cleanup(parent.Close)
		schema := "cup_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = parent.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := parent.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			require.NoError(t, err)
		})
		cfg, err := pgxpool.ParseConfig(url)
		require.NoError(t, err)
		cfg.ConnConfig.RuntimeParams["search_path"] = schema
		pool, err := pgxpool.NewWithConfig(t.Context(), cfg)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		_, err = NewPostgresStore(t.Context(), pool)
		require.NoError(t, err)
		store, err := NewPostgresStore(t.Context(), pool)
		require.NoError(t, err)
		run(t, store)
	})
}

func entrant(i int) *v1.TournamentEntry {
	id := fmt.Sprintf("00000000-0000-0000-0000-%012d", i)
	return &v1.TournamentEntry{Id: id, Players: []*v1.PlayerRef{{Uuid: id, Name: fmt.Sprintf("Player%d", i)}}, CheckedIn: true}
}

func bracketFixture(format v1.TournamentFormat, size int) cup {
	c := cup{Games: make(map[string]*series), Tournament: &v1.Tournament{
		Id: "test-cup", Rules: &v1.TournamentRules{Format: format, SwissRounds: int32(min(5, size-1))},
	}}
	for i := 1; i <= size; i++ {
		c.Tournament.Entries = append(c.Tournament.Entries, entrant(i))
	}
	return c
}

func TestFormatsAdvanceWithByesAndFinalReset(t *testing.T) {
	now := time.Date(2026, 12, 1, 20, 0, 0, 0, time.UTC)
	for _, format := range []v1.TournamentFormat{single, double, swiss, roundRobin} {
		t.Run(format.String(), func(t *testing.T) {
			for size := 2; size <= 32; size++ {
				c := bracketFixture(format, size)
				c.start(nil, now)
				for c.Tournament.Status == running && c.Round < 80 {
					for _, m := range c.Tournament.Matches {
						if m.Status == finished {
							continue
						}
						winner := m.FirstEntryId
						if m.Bracket == "final" {
							winner = m.SecondEntryId // The lower side must earn a reset.
						}
						c.closeSeries(m, winner, "test", now)
					}
					c.advance(now)
				}
				require.Equal(t, complete, c.Tournament.Status, "format %s with %d entries", format, size)
				require.NotEmpty(t, c.Tournament.WinnerEntryId)
				var played, byes int
				var reset bool
				pairs := make(map[string]bool)
				for _, m := range c.Tournament.Matches {
					if m.Resolution == "bye" {
						byes++
						continue
					}
					played++
					ids := []string{m.FirstEntryId, m.SecondEntryId}
					slices.Sort(ids)
					key := strings.Join(ids, ":")
					if format == roundRobin {
						require.False(t, pairs[key], "repeated round-robin pairing")
					}
					pairs[key] = true
					reset = reset || m.Bracket == "final-reset"
				}
				switch format {
				case single:
					require.Equal(t, size-1, played)
					if size == 3 {
						require.Equal(t, 1, byes)
					}
				case double:
					require.Equal(t, 2*(size-1)+1, played)
					require.True(t, reset)
					for _, e := range c.Tournament.Entries {
						if e.Id != c.Tournament.WinnerEntryId {
							require.EqualValues(t, 2, e.Losses)
						}
					}
				case swiss:
					require.Equal(t, min(5, size-1)*(size/2), played)
					if size%2 == 1 {
						require.Equal(t, min(5, size-1), byes)
					}
				case roundRobin:
					require.Equal(t, size*(size-1)/2, played)
				}
			}
		})
	}
}

func TestFormatsPersistRoundByRound(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		now := time.Now().UTC()
		for _, format := range []v1.TournamentFormat{single, double, swiss, roundRobin} {
			key := cupPrefix + format.String()
			require.NoError(t, edit(t.Context(), db, key, func(c *cup, _ bool) error {
				*c = bracketFixture(format, 5)
				c.start(nil, now)
				return nil
			}))
			for step := 0; step < 20; step++ {
				c, err := read[cup](t.Context(), db, key)
				require.NoError(t, err)
				if c.Tournament.Status == complete {
					break
				}
				require.NoError(t, edit(t.Context(), db, key, func(c *cup, _ bool) error {
					for _, match := range c.Tournament.Matches {
						if match.Status == preparing {
							c.closeSeries(match, match.FirstEntryId, "test", now)
						}
					}
					c.advance(now)
					return nil
				}))
			}
			c, err := read[cup](t.Context(), db, key)
			require.NoError(t, err)
			require.Equal(t, complete, c.Tournament.Status)
		}
	})
}

type rewardRecorder struct{ requests []economy.GrantRequest }

func (r *rewardRecorder) Grant(_ context.Context, request economy.GrantRequest) error {
	r.requests = append(r.requests, request)
	return nil
}

func TestCupLifecycle(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		operator := context.WithValue(ctx, identityKey{}, identity{operator: true})
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		now := time.Date(2026, 12, 1, 20, 0, 0, 0, time.UTC)
		cfg := DefaultConfig()
		var arenas []Arena
		var published []string
		locations := make(map[string]string)
		rewards := &rewardRecorder{}
		service := New(db, cfg, Dependencies{
			Player:      func(_ context.Context, id string) (*v1.PlayerRef, error) { return &v1.PlayerRef{Uuid: id}, nil },
			EnsureArena: func(_ context.Context, arena Arena) (bool, error) { arenas = append(arenas, arena); return true, nil },
			RetireArena: func(context.Context, string) error { return nil },
			Publish: func(_ context.Context, subject string, _ []byte) error {
				published = append(published, subject)
				return nil
			},
			PlayerServer: func(id string) string { return locations[id] },
			Granter:      rewards,
			Ratings: func(_ context.Context, game, mode string, ids []string, _ time.Time) (map[string]int32, error) {
				require.Equal(t, "duels/ranked", game+"/"+mode)
				require.Len(t, ids, 4)
				return map[string]int32{entrant(3).Id: 1800, entrant(2).Id: 1600}, nil
			},
		})
		service.now = func() time.Time { return now }
		r := rpc{service}
		rules := &v1.TournamentRules{Name: "Test Weekend", Game: "duels", Mode: "casual", Format: single, TeamSize: 1,
			BestOf: 3, MaxEntries: 5, SignupOpensAt: stamp(now), CheckInOpensAt: stamp(now.Add(time.Minute)),
			StartsAt: stamp(now.Add(2 * time.Minute)), Prize: &v1.TournamentPrize{Coins: 99}}
		cupID := "weekend-2026"
		_, err := r.CreateTournament(operator, connect.NewRequest(&v1.CreateTournamentRequest{TournamentId: cupID, Rules: rules}))
		require.NoError(t, err)
		for i := 1; i <= 5; i++ {
			_, err := service.enter(ctx, cupID, entrant(i).Id, false)
			require.NoError(t, err)
		}
		now = now.Add(time.Minute)
		for i := 1; i <= 4; i++ {
			_, err := service.checkIn(ctx, cupID, entrant(i).Id)
			require.NoError(t, err)
		}
		now = now.Add(time.Minute)
		key := cupPrefix + cupID
		require.NoError(t, service.tickCup(ctx, key, log))
		c, err := service.readCup(ctx, cupID)
		require.NoError(t, err)
		require.EqualValues(t, 1, c.entry(entrant(3).Id).Seed)
		require.True(t, c.entry(entrant(5).Id).Dropped)
		require.Len(t, arenas, 2)
		require.Contains(t, published, "nexus.tournament.round.start")
		require.Contains(t, published, "nexus.tournament.match.ready")

		first, second := c.Tournament.Matches[0], c.Tournament.Matches[1]
		// The losing side of the second semifinal never joins.
		locations[second.SecondEntryId] = c.Games[second.Id].Server
		// The first semifinal records two games on distinct servers.
		play := func(c cup, m *v1.TournamentMatch, winner string) *v1.MatchResultEvent {
			a, b := c.roster(m)
			return &v1.MatchResultEvent{ServerId: c.Games[m.Id].Server, At: stamp(now),
				Result: &v1.MatchResult{ResultId: "result-1", GameType: "duels", Mode: "casual", DurationSeconds: 25,
					Participants: append(slices.Clone(a), b...), Winners: c.entry(winner).Players}}
		}
		previous := play(c, first, first.FirstEntryId)
		require.NoError(t, service.ApplyVerified(ctx, previous))
		require.NoError(t, service.ApplyVerified(ctx, previous))
		require.NoError(t, service.tickCup(ctx, key, log))
		c, err = service.readCup(ctx, cupID)
		require.NoError(t, err)
		first = c.match(first.Id)
		require.EqualValues(t, 1, first.FirstWins)
		require.NotEqual(t, previous.ServerId, c.Games[first.Id].Server)
		finished := play(c, first, first.FirstEntryId)
		require.NoError(t, service.ApplyVerified(ctx, finished))
		player := context.WithValue(ctx, identityKey{}, identity{player: first.SecondEntryId})
		_, err = r.DisputeTournamentMatch(player, connect.NewRequest(&v1.DisputeTournamentMatchRequest{
			TournamentId: cupID, MatchId: first.Id, Reason: "Connection dropped",
		}))
		require.NoError(t, err)
		detail, err := r.GetTournamentDispute(operator, connect.NewRequest(&v1.GetTournamentDisputeRequest{
			TournamentId: cupID, MatchId: first.Id,
		}))
		require.NoError(t, err)
		require.Equal(t, "Connection dropped", detail.Msg.Reason)
		require.Equal(t, first.SecondEntryId, detail.Msg.ReportedBy)
		now = now.Add(cfg.JoinTimeout)
		require.NoError(t, service.tickCup(ctx, key, log))
		now = now.Add(cfg.ReviewWindow)
		require.NoError(t, service.tickCup(ctx, key, log))
		c, err = service.readCup(ctx, cupID)
		require.NoError(t, err)
		require.EqualValues(t, 1, c.Round)
		require.Equal(t, "no-show", c.match(second.Id).Resolution)
		_, err = r.ResolveTournamentMatch(operator, connect.NewRequest(&v1.ResolveTournamentMatchRequest{
			TournamentId: cupID, MatchId: first.Id, Reason: "Reviewed", WinnerEntryId: first.SecondEntryId,
		}))
		require.NoError(t, err)
		require.NoError(t, service.tickCup(ctx, key, log))
		c, err = service.readCup(ctx, cupID)
		require.NoError(t, err)
		require.EqualValues(t, 2, c.Round)
		final := c.Tournament.Matches[len(c.Tournament.Matches)-1]
		require.Equal(t, first.SecondEntryId, final.FirstEntryId)
		require.Equal(t, second.SecondEntryId, final.SecondEntryId)
		// An inconsistent verified roster never advances the bracket.
		malformed := play(c, final, final.FirstEntryId)
		malformed.Result.Participants[0] = entrant(999).Players[0]
		require.NoError(t, service.ApplyVerified(ctx, malformed))
		c, err = service.readCup(ctx, cupID)
		require.NoError(t, err)
		require.Equal(t, disputed, c.match(final.Id).Status)
		_, err = r.ResolveTournamentMatch(operator, connect.NewRequest(&v1.ResolveTournamentMatchRequest{
			TournamentId: cupID, MatchId: final.Id, Reason: "Reviewed roster dispute", WinnerEntryId: final.SecondEntryId,
		}))
		require.NoError(t, err)
		require.NoError(t, service.tickCup(ctx, key, log))
		require.NoError(t, service.tickCup(ctx, key, log))
		require.Len(t, rewards.requests, 1)
		require.Equal(t, final.SecondEntryId, rewards.requests[0].PlayerUUID)
		require.EqualValues(t, 99, rewards.requests[0].Coins)
	})
}

func TestSeasonalWindowsAcrossDST(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		start, err := time.Parse(time.RFC3339, "2026-11-01T00:30:00-07:00")
		require.NoError(t, err)
		end, err := time.Parse(time.RFC3339, "2026-11-01T01:30:00-08:00")
		require.NoError(t, err)
		require.Equal(t, 2*time.Hour, end.Sub(start))
		now := start.Add(-time.Second)
		var subjects []string
		s := New(db, DefaultConfig(), Dependencies{
			Publish: func(_ context.Context, subject string, _ []byte) error {
				subjects = append(subjects, subject)
				return nil
			},
			ValidateCatalog: func(ids []string) bool { return slices.Equal(ids, []string{"winter-title"}) },
		})
		s.now = func() time.Time { return now }
		for _, event := range []*v1.SeasonalEventRules{
			{Id: "fall-back", Name: "Fall back", Description: "Two hours in UTC", StartsAt: stamp(start), EndsAt: stamp(end),
				XpMultiplier: 2, CommunityGoal: 3, CatalogProductIds: []string{"winter-title"}},
			{Id: "duels-boost", Name: "Duels boost", Description: "Featured", StartsAt: stamp(start), EndsAt: stamp(end),
				XpMultiplier: 2, FeaturedGame: "duels", FeaturedMode: "casual", LimitedMode: true},
		} {
			require.True(t, s.validEvent(event))
			_, err := s.putEvent(ctx, event, false, "operator:test")
			require.NoError(t, err)
		}
		require.NoError(t, s.tickEvents(ctx, log))
		require.Empty(t, subjects)
		now = start.UTC()
		require.NoError(t, s.tickEvents(ctx, log))
		require.NoError(t, s.tickEvents(ctx, log))
		require.Equal(t, []string{"nexus.seasonal.event.start", "nexus.seasonal.event.start"}, subjects)
		for _, test := range []struct {
			at   time.Time
			game string
			want int64
		}{
			{start.Add(-time.Second), "duels", 1}, {start, "duels", 2}, {start.Add(time.Hour), "skywars", 2},
			{end.Add(-time.Second), "duels", 2}, {end, "duels", 1},
		} {
			got, err := s.XPMultiplier(ctx, test.game, "casual", test.at)
			require.NoError(t, err)
			require.Equal(t, test.want, got)
			catalog, err := s.CatalogAvailability(ctx, test.at)
			require.NoError(t, err)
			require.Equal(t, test.want > 1, catalog["winter-title"])
			modes, err := s.ModeAvailability(ctx, test.at)
			require.NoError(t, err)
			require.Equal(t, test.want > 1, modes["duels/casual"])
		}

		var duplicates sync.WaitGroup
		for range 4 {
			duplicates.Go(func() {
				if err := s.ApplyVerified(ctx, &v1.MatchResultEvent{ServerId: "duels-1", At: stamp(now),
					Result: &v1.MatchResult{ResultId: "first", GameType: "duels", Mode: "casual", DurationSeconds: 25, Participants: []*v1.PlayerRef{entrant(1).Players[0], entrant(2).Players[0]}}}); err != nil {
					t.Error(err)
				}
			})
		}
		duplicates.Wait()
		current, err := read[season](ctx, db, eventPrefix+"fall-back")
		require.NoError(t, err)
		require.EqualValues(t, 1, current.Event.Progress)
		now = end.UTC()
		require.NoError(t, s.tickEvents(ctx, log))
		require.Len(t, subjects, 4)
		require.Equal(t, "nexus.seasonal.event.end", subjects[3])
	})
}
