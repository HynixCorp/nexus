package progression

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"maps"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	"sigs.k8s.io/yaml"
)

const (
	alice = "10000000-0000-4000-8000-000000000001"
	bob   = "10000000-0000-4000-8000-000000000002"
	carol = "10000000-0000-4000-8000-000000000003"
)

type fakeEconomy struct {
	granted map[string]Reward
	premium map[string]bool
	fail    bool
}

func (f *fakeEconomy) GrantProgressionReward(_ context.Context, player, key, _ string, reward Reward) error {
	if f.fail {
		return errors.New("economy unavailable")
	}
	f.granted[player+":"+key] = reward
	return nil
}

func (f *fakeEconomy) HasPremiumPass(_ context.Context, player, season string) (bool, error) {
	return f.premium[player+":"+season], nil
}

type fakePublisher struct {
	events map[string]*v1.ProgressionEvent
}

func (p fakePublisher) Publish(_ context.Context, subject string, raw []byte) error {
	event := new(v1.ProgressionEvent)
	if err := proto.Unmarshal(raw, event); err != nil {
		return err
	}
	p.events[subject+":"+event.Id] = event
	return nil
}

func as(t *testing.T, role string) context.Context {
	return context.WithValue(t.Context(), callerKey{}, caller{role: role, subject: role + ":tester"})
}

func eachStore(t *testing.T, run func(*testing.T, Store)) {
	t.Helper()
	t.Run("memory", func(t *testing.T) { run(t, NewMemoryStore()) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("NEXUS_TEST_POSTGRES_URL")
		if url == "" {
			t.Skip("NEXUS_TEST_POSTGRES_URL is not set")
		}
		pool, err := pgxpool.New(t.Context(), url)
		require.NoError(t, err)
		t.Cleanup(pool.Close)
		schema := "progression_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
		_, err = pool.Exec(t.Context(), "CREATE SCHEMA "+schema)
		require.NoError(t, err)
		t.Cleanup(func() {
			_, err := pool.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
			require.NoError(t, err)
		})
		config, err := pgxpool.ParseConfig(url)
		require.NoError(t, err)
		config.ConnConfig.RuntimeParams["search_path"] = schema
		isolated, err := pgxpool.NewWithConfig(t.Context(), config)
		require.NoError(t, err)
		t.Cleanup(isolated.Close)
		// Opening the store twice proves its migrations are idempotent.
		_, err = NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		store, err := NewPostgresStore(t.Context(), isolated)
		require.NoError(t, err)
		run(t, store)
	})
}

func testService(t *testing.T, store Store, modify func(*Config)) (*Service, *fakeEconomy, *time.Time) {
	t.Helper()
	cfg, err := LoadConfig("")
	require.NoError(t, err)
	if modify != nil {
		modify(&cfg)
	}
	economy := &fakeEconomy{granted: make(map[string]Reward), premium: make(map[string]bool)}
	s, err := New(t.Context(), store, cfg, economy)
	require.NoError(t, err)
	// Carry sub-microsecond nanoseconds, as Linux clocks do, so precision mismatches with
	// stored (microsecond) timestamps fail on every OS rather than only in CI.
	at := time.Now().UTC().Truncate(time.Second).Add(123456789 * time.Nanosecond)
	s.now = func() time.Time { return at }
	return s, economy, &at
}

func duel(at time.Time, resultID, mode, winner, loser string, stats map[string]int64) *v1.MatchResultEvent {
	w := &v1.PlayerRef{Uuid: winner, Name: "Winner"}
	l := &v1.PlayerRef{Uuid: loser, Name: "Opponent"}
	return &v1.MatchResultEvent{ServerId: "arena-one", At: timestamppb.New(at), Result: &v1.MatchResult{
		ResultId: resultID, GameType: "duels", Mode: mode, DurationSeconds: 100,
		Winners: []*v1.PlayerRef{w}, Participants: []*v1.PlayerRef{w, l},
		Stats: map[string]*v1.StatDeltas{
			winner: {Deltas: stats}, loser: {Deltas: map[string]int64{"games_played": 1}},
		},
	}}
}

func TestIngestionAndAntiFarm(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, func(c *Config) {
			c.XP[0].DailySoftCap = 25
		})
		event := duel(*at, "eligible", "casual", alice, bob, map[string]int64{"games_played": 2, "new_stat": 3})
		var group sync.WaitGroup
		errs := make(chan error, 4)
		for range 4 {
			group.Go(func() { errs <- s.Ingest(t.Context(), event, true) })
		}
		group.Wait()
		close(errs)
		for err := range errs {
			require.NoError(t, err)
		}
		farm := proto.CloneOf(event)
		farm.Result.ResultId, farm.Result.DurationSeconds = "short", 1
		require.NoError(t, s.Ingest(t.Context(), farm, true))
		farm = proto.CloneOf(event)
		farm.Result.ResultId, farm.Result.Participants = "solo", farm.Result.Winners
		require.NoError(t, s.Ingest(t.Context(), farm, true))
		farm = proto.CloneOf(event)
		farm.Result.ResultId = "custom"
		require.NoError(t, s.Ingest(t.Context(), farm, false))
		farm = proto.CloneOf(event)
		farm.Result.ResultId = "discounted"
		require.NoError(t, s.Ingest(t.Context(), farm, true))

		res, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		require.Equal(t, int64(32), res.Msg.Profile.Level.TotalXp)
		require.Equal(t, int64(10), res.Msg.Profile.Games[0].Lifetime["games_played"])
		require.Equal(t, int64(15), res.Msg.Profile.Games[0].Season["new_stat"])
		require.Equal(t, int32(1), res.Msg.Profile.Achievements[0].Tier)
		// Retroactive definitions use the same aggregate, without replay.
		restarted, _, _ := testService(t, store, func(c *Config) {
			c.Achievements = append(c.Achievements, AchievementRule{ID: "special", Name: "Special",
				Goal: Goal{Game: "duels", Mode: "casual", Stat: "new_stat"}, Tiers: []int64{1, 10, 20}})
		})
		res, err = restarted.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		require.Equal(t, int32(2), res.Msg.Profile.Achievements[1].Tier)
	})
}

func TestQuestsBattlePassAndRewardRetry(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, economy, at := testService(t, store, func(c *Config) {
			c.Quests = []QuestRule{
				{"daily-play", "Daily Play", "daily", Goal{Game: "duels", Mode: "ranked", Stat: "games_played"}, 2, Reward{Coins: 10}},
				{"daily-win", "Daily Win", "daily", Goal{Game: "duels", Mode: "ranked", Stat: "wins"}, 2, Reward{Coins: 20}},
				{"weekly-play", "Weekly Play", "weekly", Goal{Stat: "games_played"}, 2, Reward{Coins: 30}},
			}
		})
		lobby := as(t, "lobby")
		quests, err := s.GetQuests(lobby, connect.NewRequest(&v1.GetQuestsRequest{ActorUuid: alice, GameType: "duels"}))
		require.NoError(t, err)
		require.Len(t, quests.Msg.Quests, 2)
		first := quests.Msg.Quests[0]
		require.True(t, first.CanReroll)
		reroll := connect.NewRequest(&v1.RerollQuestRequest{ActorUuid: alice, QuestId: first.Id})
		replacement, err := s.RerollQuest(lobby, reroll)
		require.NoError(t, err)
		require.NotEqual(t, first.DefinitionId, replacement.Msg.Quest.DefinitionId)
		again, err := s.RerollQuest(lobby, reroll)
		require.NoError(t, err)
		require.Equal(t, replacement.Msg.Quest.Id, again.Msg.Quest.Id)
		claim := connect.NewRequest(&v1.ClaimQuestRequest{ActorUuid: alice, QuestId: replacement.Msg.Quest.Id})
		_, err = s.ClaimQuest(lobby, claim)
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		rankedStats := map[string]int64{"games_played": 2, "wins": 2}
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "wrong-mode", "casual", alice, bob, rankedStats), true))
		_, err = s.ClaimQuest(lobby, claim)
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "ranked", "ranked", alice, bob, rankedStats), true))
		for range 2 {
			claimed, err := s.ClaimQuest(lobby, claim)
			require.NoError(t, err)
			require.True(t, claimed.Msg.Quest.Claimed)
		}

		pass, err := s.GetBattlePass(lobby, connect.NewRequest(&v1.GetBattlePassRequest{ActorUuid: alice}))
		require.NoError(t, err)
		require.Equal(t, int64(120), pass.Msg.Progress.Xp)
		require.Equal(t, "season-1", pass.Msg.Progress.Season.Id)
		require.False(t, pass.Msg.Progress.PremiumUnlocked)
		claimTier := func(tier int32, track v1.BattlePassTrack) (*connect.Response[v1.ClaimBattlePassRewardResponse], error) {
			return s.ClaimBattlePassReward(lobby, connect.NewRequest(&v1.ClaimBattlePassRewardRequest{
				ActorUuid: alice, SeasonId: "season-1", Tier: tier, Track: track,
			}))
		}
		_, err = claimTier(2, freeTrack)
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		_, err = claimTier(1, premiumTrack)
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		economy.premium[alice+":season-1"] = true
		for _, track := range []v1.BattlePassTrack{freeTrack, premiumTrack, premiumTrack} {
			_, err := claimTier(1, track)
			require.NoError(t, err)
		}

		publisher := fakePublisher{events: make(map[string]*v1.ProgressionEvent)}
		log := slog.New(slog.NewTextHandler(io.Discard, nil))
		economy.fail = true
		require.NoError(t, s.flush(t.Context(), publisher, log))
		require.Empty(t, economy.granted)
		*at = at.Add(2 * time.Minute)
		economy.fail = false
		require.NoError(t, s.flush(t.Context(), publisher, log))
		require.NoError(t, s.flush(t.Context(), publisher, log))
		require.Len(t, economy.granted, 4) // Quest, level 2, and both pass tracks.
		kinds := make(map[v1.ProgressionEventKind]bool)
		for _, event := range publisher.events {
			kinds[event.Kind] = true
		}
		require.Len(t, kinds, 4)
		require.True(t, slices.ContainsFunc(slices.Collect(maps.Values(economy.granted)), func(r Reward) bool {
			return slices.Equal(r.Items, []string{"ember-burst"})
		}))
		*at = at.Add(8 * 24 * time.Hour)
		current, err := s.GetQuests(lobby, connect.NewRequest(&v1.GetQuestsRequest{ActorUuid: alice}))
		require.NoError(t, err)
		for _, q := range current.Msg.Quests {
			require.Zero(t, q.Progress)
			require.NotEqual(t, first.Id, q.Id)
		}
		replayed, err := s.ClaimQuest(lobby, claim)
		require.NoError(t, err)
		require.True(t, replayed.Msg.Quest.Claimed)
	})
}

func TestLeaderboardsAndPrivacy(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, nil)
		peer, _, _ := testService(t, store, nil)
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "a", "casual", alice, carol, map[string]int64{"wins": 5}), true))
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "b", "casual", bob, carol, map[string]int64{"wins": 5}), true))
		require.NoError(t, s.Ingest(t.Context(), duel(*at, "c", "casual", carol, bob, map[string]int64{"wins": 3}), true))

		lobby := as(t, "lobby")
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			req := &v1.GetProgressionLeaderboardRequest{Period: period, GameType: "duels", StatKey: "wins", Limit: 1, ActorUuid: carol}
			got, err := peer.GetProgressionLeaderboard(lobby, connect.NewRequest(req))
			require.NoError(t, err)
			require.Len(t, got.Msg.Entries, 1)
			require.Equal(t, alice, got.Msg.Entries[0].Player.Uuid)
			require.Equal(t, int64(3), got.Msg.MyRank.Rank)
		}

		_, err := s.SetProgressionPrivacy(lobby, connect.NewRequest(&v1.SetProgressionPrivacyRequest{ActorUuid: alice, Private: true}))
		require.NoError(t, err)
		req := &v1.GetProgressionLeaderboardRequest{GameType: "duels", StatKey: "wins", Limit: 10, ActorUuid: alice}
		got, err := peer.GetProgressionLeaderboard(t.Context(), connect.NewRequest(req))
		require.NoError(t, err)
		require.Nil(t, got.Msg.MyRank)
		require.Equal(t, []string{bob, carol}, []string{got.Msg.Entries[0].Player.Uuid, got.Msg.Entries[1].Player.Uuid})
		own, err := peer.GetProgressionLeaderboard(lobby, connect.NewRequest(req))
		require.NoError(t, err)
		require.Equal(t, int64(1), own.Msg.MyRank.Rank)
		profile := connect.NewRequest(&v1.GetProgressionProfileRequest{ActorUuid: alice, PlayerUuid: alice})
		_, err = s.GetProgressionProfile(t.Context(), profile)
		require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))
		private, err := s.GetProgressionProfile(lobby, profile)
		require.NoError(t, err)
		require.True(t, private.Msg.Profile.Private)
	})
}

func TestEloAndSeasonIsolation(t *testing.T) {
	for _, tc := range []struct {
		rating, opponent, k int32
		result              float64
		want                int32
	}{
		{1200, 1200, 48, 1, 1224},
		{1200, 1200, 48, 0, 1176},
		{1600, 1200, 32, 1, 1603},
		{1200, 1600, 32, 1, 1229},
		{1600, 1200, 32, 0.5, 1587},
	} {
		require.Equal(t, tc.want, eloUpdate(tc.rating, tc.k, tc.result-eloExpected(tc.rating, tc.opponent), 1))
	}
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, func(c *Config) { c.Ranked.Placements = 2 })
		original := *at
		event := duel(original, "first-rated", "ranked", alice, bob, nil)
		require.NoError(t, s.Ingest(t.Context(), event, true))
		require.NoError(t, s.Ingest(t.Context(), event, true))
		state, err := s.QueueRatings(t.Context(), "duels", "ranked", []string{alice, bob, carol}, *at)
		require.NoError(t, err)
		require.Equal(t, map[string]int32{alice: 1224, bob: 1176, carol: 1200}, state)
		req := connect.NewRequest(&v1.GetProgressionLeaderboardRequest{Metric: ratingMetric, GameType: "duels", Mode: "ranked", Period: seasonal})
		leaders, err := s.GetProgressionLeaderboard(t.Context(), req)
		require.NoError(t, err)
		require.Empty(t, leaders.Msg.Entries)

		require.NoError(t, s.Ingest(t.Context(), duel(original.Add(time.Minute), "second-rated", "ranked", alice, bob, nil), true))
		*at = original.Add(time.Hour)
		leaders, err = s.GetProgressionLeaderboard(t.Context(), req)
		require.NoError(t, err)
		require.Len(t, leaders.Msg.Entries, 2)
		require.Equal(t, int64(1245), leaders.Msg.Entries[0].Value)
		future := original.AddDate(0, 0, 22)
		*at = future
		require.NoError(t, s.decayBoards(t.Context(), *at))
		leaders, err = s.GetProgressionLeaderboard(t.Context(), req)
		require.NoError(t, err)
		require.Equal(t, int64(1215), leaders.Msg.Entries[0].Value)

		admin := as(t, "admin")
		_, err = s.EndProgressionSeason(admin, connect.NewRequest(&v1.EndProgressionSeasonRequest{SeasonId: "season-1"}))
		require.NoError(t, err)
		_, err = s.StartProgressionSeason(admin, connect.NewRequest(&v1.StartProgressionSeasonRequest{Season: &v1.ProgressionSeason{
			Id: "season-2", DisplayName: "Season 2", StartsAt: timestamppb.New(*at), EndsAt: timestamppb.New(at.AddDate(0, 0, 90)),
		}}))
		require.NoError(t, err)
		state, err = s.QueueRatings(t.Context(), "duels", "ranked", []string{alice}, *at)
		require.NoError(t, err)
		require.Equal(t, int32(1200), state[alice])
		levels, err := s.GetProgressionLeaderboard(t.Context(), req)
		require.NoError(t, err)
		require.Empty(t, levels.Msg.Entries)
	})
}

func TestPassItemsMatchCosmeticCatalog(t *testing.T) {
	config, err := LoadConfig("")
	require.NoError(t, err)
	catalog, err := os.ReadFile("../../../features/cosmetics/src/main/resources/catalog.yml")
	require.NoError(t, err)
	var content struct {
		Items map[string]struct{} `json:"items"`
	}
	require.NoError(t, yaml.Unmarshal(catalog, &content))
	for _, tier := range config.Pass {
		for _, item := range append(slices.Clone(tier.Free.Items), tier.Premium.Items...) {
			require.Contains(t, content.Items, item)
		}
	}
}

func TestOperatorGrantAndResetIdempotency(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, at := testService(t, store, nil)
		admin := as(t, "admin")
		event := duel(*at, "played-before-reset", "casual", alice, bob, map[string]int64{"games_played": 1})
		require.NoError(t, s.Ingest(t.Context(), event, true))
		grant := &v1.GrantProgressionXpRequest{PlayerUuid: alice, Xp: 200, Reason: "Event", IdempotencyKey: "grant-1"}
		_, err := s.GrantProgressionXp(as(t, "lobby"), connect.NewRequest(grant))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		for range 2 {
			got, err := s.GrantProgressionXp(admin, connect.NewRequest(grant))
			require.NoError(t, err)
			require.Equal(t, int64(215), got.Msg.Level.TotalXp)
		}
		grant.Xp++
		_, err = s.GrantProgressionXp(admin, connect.NewRequest(grant))
		require.Equal(t, connect.CodeAlreadyExists, connect.CodeOf(err))
		reset := connect.NewRequest(&v1.ResetProgressionRequest{PlayerUuid: alice, Reason: "Support", IdempotencyKey: "reset-1"})
		_, err = s.ResetProgression(admin, reset)
		require.NoError(t, err)
		late := duel(at.Add(-time.Second), "late-before-reset", "casual", alice, bob, map[string]int64{"games_played": 1})
		require.NoError(t, s.Ingest(t.Context(), late, true))
		*at = at.Add(time.Second)
		after := duel(*at, "played-after-reset", "casual", alice, bob, map[string]int64{"games_played": 1})
		require.NoError(t, s.Ingest(t.Context(), after, true))
		_, err = s.ResetProgression(admin, reset)
		require.NoError(t, err)
		got, err := s.GetProgressionProfile(t.Context(), connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		require.Equal(t, int64(15), got.Msg.Profile.Level.TotalXp)
		require.Equal(t, int64(1), got.Msg.Profile.Games[0].Lifetime["games_played"])
	})
}
