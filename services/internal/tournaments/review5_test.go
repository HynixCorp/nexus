package tournaments

import (
	"context"
	"fmt"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

func reviewRules(now time.Time) *v1.TournamentRules {
	return &v1.TournamentRules{
		Name: "Review Cup", Game: "duels", Mode: "casual", Format: single, TeamSize: 1,
		BestOf: 1, MaxEntries: 4, SignupOpensAt: stamp(now), CheckInOpensAt: stamp(now.Add(time.Minute)),
		StartsAt: stamp(now.Add(2 * time.Minute)),
	}
}

func reviewCaller(ctx context.Context, index int) context.Context {
	return context.WithValue(ctx, identityKey{}, identity{player: entrant(index).Id})
}

func reviewCreate(ctx context.Context, s *Service, id string, rules *v1.TournamentRules) error {
	_, err := (rpc{s}).CreateTournament(ctx, connect.NewRequest(&v1.CreateTournamentRequest{TournamentId: id, Rules: rules}))
	return err
}

func TestReview5StaffPrizesAndCalendar(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		now := time.Now().UTC().Truncate(time.Second)
		cfg := DefaultConfig()
		s := New(db, cfg, Dependencies{
			Roles: func(_ context.Context, id string) ([]string, error) {
				for i, role := range []string{"helper", "host", "moderator", "senior_moderator", "admin", "owner"} {
					if id == entrant(i+1).Id {
						return []string{role}, nil
					}
				}
				return nil, nil
			},
			Player:        func(_ context.Context, id string) (*v1.PlayerRef, error) { return &v1.PlayerRef{Uuid: id}, nil },
			ValidatePrize: func([]string) bool { return true },
			CommunityPrizeCost: func(ids []string) (int64, bool) {
				return 50, ids[0] != "gem-cosmetic"
			},
		})
		s.now = func() time.Time { return now }
		r := rpc{s}
		operator := context.WithValue(t.Context(), identityKey{}, identity{operator: true, subject: "admin:ops"})
		for i, name := range []string{"helper", "host", "moderator", "senior", "admin", "owner", "operator"} {
			actor := reviewCaller(t.Context(), i+1)
			if name == "operator" {
				actor = operator
			}
			size := reviewRules(now)
			size.Prize = &v1.TournamentPrize{Coins: 1000}
			large := reviewCreate(actor, s, name+"-large", size)
			size.Prize = &v1.TournamentPrize{ItemIds: []string{"gem-cosmetic"}}
			gem := reviewCreate(actor, s, name+"-gem", size)
			event := &v1.SeasonalEventRules{
				Id: name + "-event", Name: "Seasonal Event", Description: "A short event.", StartsAt: stamp(now.Add(time.Hour)),
				EndsAt: stamp(now.Add(2 * time.Hour)), FeaturedGame: "duels", FeaturedMode: "special", LimitedMode: true,
				XpMultiplier: 2,
			}
			_, schedule := r.PutSeasonalEvent(actor, connect.NewRequest(&v1.PutSeasonalEventRequest{Rules: event, ConfirmLimitedMode: true}))
			switch name {
			case "admin", "owner", "operator":
				require.NoError(t, large)
				require.NoError(t, gem)
				require.NoError(t, schedule)
			case "moderator", "senior":
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(large))
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(gem))
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(schedule))
				size.Prize = &v1.TournamentPrize{Coins: cfg.CommunityPrizeCoins - 50, ItemIds: []string{"coin-cosmetic"}}
				require.NoError(t, reviewCreate(actor, s, name+"-small", size))
				_, err := r.EnterTournament(actor, connect.NewRequest(&v1.EnterTournamentRequest{TournamentId: name + "-small"}))
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
				c, err := s.readCup(t.Context(), name+"-small")
				require.NoError(t, err)
				require.Empty(t, c.Tournament.Entries)
				require.Equal(t, caller(actor).player, c.Funder)
				require.Len(t, c.Audit, 1)
				require.Equal(t, size.Prize.GetCoins(), c.Audit[0].Prize.GetCoins())
			default:
				require.Error(t, large)
				require.Error(t, gem)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(schedule))
			}
		}
		rules := &v1.SeasonalEventRules{Id: "confirmed", Name: "Confirmed mode", Description: "An opted-in mode.",
			StartsAt: stamp(now.Add(time.Hour)), EndsAt: stamp(now.Add(2 * time.Hour)), XpMultiplier: 2,
			FeaturedGame: "duels", FeaturedMode: "special", LimitedMode: true}
		put := func(rules *v1.SeasonalEventRules, confirm bool) error {
			_, err := r.PutSeasonalEvent(operator, connect.NewRequest(&v1.PutSeasonalEventRequest{Rules: rules, ConfirmLimitedMode: confirm}))
			return err
		}
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(put(rules, false)))
		invalid := proto.CloneOf(rules)
		invalid.XpMultiplier = 3
		require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(put(invalid, true)))
		invalid.XpMultiplier = 2
		invalid.EndsAt = stamp(now.Add(cfg.MaxEventDuration + 2*time.Hour))
		require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(put(invalid, true)))
		require.NoError(t, put(rules, true))
		now = now.Add(90 * time.Minute)
		_, err := r.PutSeasonalEvent(operator, connect.NewRequest(&v1.PutSeasonalEventRequest{CancelEventId: "confirmed"}))
		require.NoError(t, err)
		event, err := read[season](t.Context(), db, eventPrefix+"confirmed")
		require.NoError(t, err)
		require.Len(t, event.Audit, 2)
		require.Equal(t, "admin:ops", event.Audit[0].Actor)
		require.True(t, event.Audit[0].Season.LimitedMode)
		require.Equal(t, "cancel", event.Audit[1].Action)
		require.True(t, event.active(now.Add(-time.Second), cfg.MaxEventDuration))
		require.False(t, event.active(now, cfg.MaxEventDuration))
	})
}

func TestReview5StaffConflictChecks(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Now().UTC()
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		moderator, opponent := entrant(1).Id, entrant(2).Id
		s := New(db, DefaultConfig(), Dependencies{
			Roles: func(_ context.Context, id string) ([]string, error) {
				if id == moderator {
					return []string{"moderator"}, nil
				}
				return nil, nil
			},
			LinkedPlayers: func(_ context.Context, id string) ([]string, error) {
				if id == moderator {
					return []string{opponent}, nil
				}
				return nil, nil
			},
			EnsureArena: func(context.Context, Arena) (bool, error) { return false, nil },
			Publish:     func(context.Context, string, []byte) error { return nil },
			Party: func(_ context.Context, _ string) (*v1.Party, error) {
				return &v1.Party{Leader: &v1.PlayerRef{Uuid: opponent},
					Members: []*v1.PlayerRef{{Uuid: opponent}, {Uuid: moderator}}}, nil
			},
		})
		s.now = func() time.Time { return now }

		rules := reviewRules(now)
		rules.TeamSize = 2
		require.NoError(t, reviewCreate(reviewCaller(ctx, 1), s, "duo-cup", rules))
		_, err := s.enter(ctx, "duo-cup", opponent, true)
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))

		fixture := bracketFixture(single, 3)
		fixture.Tournament.Rules = reviewRules(now.Add(-time.Hour))
		require.NoError(t, edit(ctx, db, cupPrefix+"test-cup", func(c *cup, _ bool) error {
			*c = fixture
			return nil
		}))
		require.NoError(t, s.tickCup(ctx, cupPrefix+"test-cup", log))
		c, err := s.readCup(ctx, "test-cup")
		require.NoError(t, err)
		require.True(t, c.member(moderator).Dropped)
		require.False(t, c.member(opponent).Dropped)
		m := c.Tournament.Matches[0]
		require.NoError(t, s.editCup(ctx, "test-cup", func(c *cup) error {
			c.match(m.Id).Status = disputed
			return nil
		}))
		_, err = (rpc{s}).ResolveTournamentMatch(reviewCaller(ctx, 1), connect.NewRequest(&v1.ResolveTournamentMatchRequest{
			TournamentId: "test-cup", MatchId: m.Id, Reason: "Conflicting ruling", WinnerEntryId: opponent,
		}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
	})
}

func TestReview5CommunityCupLimits(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		now := time.Now().UTC().Truncate(time.Second)
		s := New(db, DefaultConfig(), Dependencies{Supporter: func(context.Context, string) (string, error) { return "lantern", nil }})
		s.now = func() time.Time { return now }
		ctx := reviewCaller(t.Context(), 1)
		type createResult struct {
			id  string
			err error
		}
		results := make(chan createResult, 12)
		var callers sync.WaitGroup
		for i := range cap(results) {
			callers.Go(func() {
				id := fmt.Sprintf("cup-%d", i)
				results <- createResult{id, reviewCreate(ctx, s, id, reviewRules(now))}
			})
		}
		callers.Wait()
		close(results)
		var accepted []string
		for result := range results {
			if result.err == nil {
				accepted = append(accepted, result.id)
			} else {
				require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(result.err))
			}
		}
		require.Len(t, accepted, 1)
		closeCup := func(id string) {
			require.NoError(t, s.editCup(ctx, id, func(c *cup) error {
				c.Tournament.Status, c.ClosedAt = canceled, now.Unix()
				return nil
			}))
		}
		closeCup(accepted[0])
		require.NoError(t, reviewCreate(ctx, s, "second", reviewRules(now)))
		closeCup("second")
		require.Equal(t, connect.CodeResourceExhausted, connect.CodeOf(reviewCreate(ctx, s, "third", reviewRules(now))))
		require.NoError(t, reviewCreate(reviewCaller(t.Context(), 2), s, "other-owner", reviewRules(now)))
		now = now.Add(24 * time.Hour)
		require.NoError(t, reviewCreate(ctx, s, "third", reviewRules(now)))
	})
}

func TestReview5CupWorkAndRetention(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Now().UTC().Truncate(time.Second)
		cfg := DefaultConfig()
		var retired []string
		s := New(db, cfg, Dependencies{RetireArena: func(_ context.Context, id string) error {
			retired = append(retired, id)
			return nil
		}})
		s.now = func() time.Time { return now }
		historical := now.Add(-2 * cfg.CupRetention)
		var archived cup
		archived.Tournament = &v1.Tournament{Status: complete, Rules: reviewRules(historical)}
		archived.Audit = []auditEntry{{Actor: "admin:review", Action: "create", At: historical}}
		for i := range 1000 {
			require.NoError(t, edit(ctx, db, fmt.Sprintf("cup:historical-%04d", i), func(c *cup, _ bool) error {
				*c = archived
				return nil
			}))
		}
		// A legacy abandoned running cup has no Activity field.
		abandoned := bracketFixture(single, 2)
		abandoned.Tournament.Rules = reviewRules(historical)
		abandoned.Tournament.Status = running
		abandoned.Games["1-1"] = &series{Server: "cup-test-cup-1-1-1"}
		require.NoError(t, edit(ctx, db, "cup:test-cup", func(c *cup, _ bool) error { *c = abandoned; return nil }))
		upcoming := bracketFixture(single, 2)
		upcoming.Tournament.Rules = reviewRules(now)
		require.NoError(t, edit(ctx, db, "cup:upcoming", func(c *cup, _ bool) error { *c = upcoming; return nil }))

		start := time.Now()
		keys, err := db.cupWork(ctx, now, "", pageSize)
		require.NoError(t, err)
		require.Equal(t, []string{"cup:test-cup"}, keys)
		t.Logf("selected one due cup among 1,002 documents in %s", time.Since(start))

		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		require.NoError(t, s.tickCup(ctx, keys[0], log))
		require.Equal(t, []string{"cup-test-cup-1-1-1"}, retired)
		c, err := s.readCup(ctx, "test-cup")
		require.NoError(t, err)
		require.Equal(t, canceled, c.Tournament.Status)
		keys, err = db.cupWork(ctx, now, "", pageSize)
		require.NoError(t, err)
		require.Empty(t, keys)
		for range 12 {
			require.NoError(t, s.archiveCups(ctx, now))
		}
		_, err = s.readCup(ctx, "historical-0000")
		require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))
		tombstone, err := read[cup](ctx, db, "cup:historical-0000")
		require.NoError(t, err)
		require.Nil(t, tombstone.Tournament)
		require.Equal(t, archived.Audit, tombstone.Audit)
		keys, err = db.list(ctx, cupPrefix, "", pageSize)
		require.NoError(t, err)
		require.Equal(t, []string{"cup:test-cup", "cup:upcoming"}, keys)
		now = now.Add(cfg.CupRetention)
		require.NoError(t, s.archiveCups(ctx, now))
		_, err = s.readCup(ctx, "test-cup")
		require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))
	})
}

func TestReview5ForfeitAndByeNeverPublishSharedResults(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := time.Now().UTC()
		cfg := DefaultConfig()
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		locations := map[string]string{}
		credited := 0
		s := New(db, cfg, Dependencies{
			EnsureArena:     func(context.Context, Arena) (bool, error) { return true, nil },
			RetireArena:     func(context.Context, string) error { return nil },
			Publish:         func(context.Context, string, []byte) error { return nil },
			PlayerServer:    func(id string) string { return locations[id] },
			PublishVerified: func(context.Context, *v1.MatchResultEvent) error { credited++; return nil },
		})
		s.now = func() time.Time { return now }
		c := bracketFixture(single, 3)
		c.Tournament.Rules = reviewRules(now.Add(-time.Hour))
		key := cupPrefix + c.Tournament.Id
		require.NoError(t, edit(ctx, db, key, func(state *cup, _ bool) error { *state = c; return nil }))
		require.NoError(t, s.tickCup(ctx, key, log))
		c, err := read[cup](ctx, db, key)
		require.NoError(t, err)
		var arena *v1.TournamentMatch
		for _, m := range c.Tournament.Matches {
			if m.Status == ready {
				arena = m
			} else {
				require.Equal(t, "bye", m.Resolution)
			}
		}
		require.NotNil(t, arena)
		server := c.Games[arena.Id].Server
		locations[arena.FirstEntryId] = server
		now = now.Add(cfg.JoinTimeout + time.Second)
		require.NoError(t, s.tickCup(ctx, key, log))
		latest, err := read[cup](ctx, db, key)
		require.NoError(t, err)
		require.Equal(t, "no-show", latest.match(arena.Id).Resolution)

		// A late, otherwise eligible arena result cannot override the forfeit
		// or mint credit after the bracket closed the leg.
		a, b := c.roster(arena)
		require.NoError(t, s.AdmitArenaResult(ctx, &v1.MatchResultEvent{ServerId: server, At: stamp(now),
			Result: &v1.MatchResult{ResultId: "late", GameType: "duels", Mode: "casual", DurationSeconds: 60,
				Participants: append(a, b...), Winners: a},
		}))
		require.NoError(t, s.tickCup(ctx, key, log))
		require.Zero(t, credited)
	})
}
