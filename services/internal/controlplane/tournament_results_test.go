package controlplane

import (
	"context"
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/progression"
	"github.com/HynixCorp/nexus/services/internal/tournaments"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

type arenaResultBus struct {
	*fakeBus
	publish func(context.Context, *v1.MatchResultEvent) error
}

func (b arenaResultBus) publishVerifiedMatch(ctx context.Context, _ ed25519.PrivateKey, event *v1.MatchResultEvent) error {
	return b.publish(ctx, event)
}

func (arenaResultBus) matchParticipantsPresent(string, map[string]bool, time.Time, time.Time) (bool, bool) {
	return true, true
}

func TestTournamentShortResultPreservesSharedProgress(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		ctx, stop := context.WithCancel(t.Context())
		defer stop()
		const cupID = "result-review"
		arena := func(id string) *api.MinecraftServer {
			cr := credentialServer(id, api.KindMinigame, api.PersistenceEphemeral)
			cr.Spec.TemplateRef, cr.Spec.GameType = "duels", "duels"
			cr.Spec.Settings = map[string]string{tournamentArenaSetting: id, "game.mode": "casual",
				"tournament.first": ownerID, "tournament.second": friendID}
			return cr
		}
		short, eligible := arena("cup-result-review-1-1-1"), arena("cup-result-review-1-1-2")
		template := &api.ServerTemplate{ObjectMeta: metav1.ObjectMeta{Name: "duels", Namespace: "nexus"},
			Spec: api.ServerTemplateSpec{Kind: api.KindMinigame, GameType: "duels"}}
		service, fake := testServiceWith(t, store, template, short, eligible)
		public, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		service.UseCredentialIssuance(private, nil)
		t.Cleanup(service.credentials.queue.ShutDown)

		var cups tournaments.Store = tournaments.NewMemoryStore()
		var progressStore progression.Store = progression.NewMemoryStore()
		if pg, ok := store.(*postgresStore); ok {
			cups, err = tournaments.NewPostgresStore(ctx, pg.pool)
			require.NoError(t, err)
			progressStore, err = progression.NewPostgresStore(ctx, pg.pool)
			require.NoError(t, err)
		}
		progressConfig, err := progression.LoadConfig("")
		require.NoError(t, err)
		progress, err := progression.New(ctx, progressStore, progressConfig, nil)
		require.NoError(t, err)
		shared := make(chan string, 4)
		service.bus = arenaResultBus{fake, func(ctx context.Context, event *v1.MatchResultEvent) error {
			if err := service.ingestVerifiedMatch(ctx, event); err != nil {
				return err
			}
			if err := progress.Ingest(ctx, event, true); err != nil {
				return err
			}
			shared <- event.ServerId
			return nil
		}}

		tournament := tournaments.New(cups, tournaments.DefaultConfig(), tournaments.Dependencies{
			Player: func(_ context.Context, id string) (*v1.PlayerRef, error) {
				return &v1.PlayerRef{Uuid: id, Name: "Entrant"}, nil
			},
			EnsureArena:     func(context.Context, tournaments.Arena) (bool, error) { return true, nil },
			RetireArena:     func(context.Context, string) error { return nil },
			PlayerServer:    fake.PlayerServer,
			Publish:         func(context.Context, string, []byte) error { return nil },
			PublishVerified: service.PublishTournamentMatch,
		})
		service.ConfigureTournamentArenas(1, tournament.AdmitArenaResult)
		mux := http.NewServeMux()
		mux.Handle(tournament.Handler(public, service.log))
		server := httptest.NewServer(mux)
		defer server.Close()
		client := nexusv1connect.NewTournamentServiceClient(server.Client(), server.URL)
		token, err := platform.SignToken(private, platform.Claims{Role: "admin", Subject: "admin:review"})
		require.NoError(t, err)
		now := time.Now()
		create := connect.NewRequest(&v1.CreateTournamentRequest{TournamentId: cupID,
			Rules: &v1.TournamentRules{Name: "Regression Cup", Game: "duels", Mode: "casual",
				Format: v1.TournamentFormat_TOURNAMENT_FORMAT_SINGLE_ELIMINATION, BestOf: 3, TeamSize: 1, MaxEntries: 2,
				SignupOpensAt: timestamppb.New(now.Add(-time.Minute)), CheckInOpensAt: timestamppb.New(now.Add(500 * time.Millisecond)),
				StartsAt: timestamppb.New(now.Add(2 * time.Second)),
			}})
		create.Header().Set("Authorization", "Bearer "+token)
		_, err = client.CreateTournament(ctx, create)
		require.NoError(t, err)
		for _, id := range []string{ownerID, friendID} {
			entry := connect.NewRequest(&v1.EnterTournamentRequest{TournamentId: cupID, PlayerUuid: id})
			entry.Header().Set("Authorization", "Bearer "+token)
			_, err = client.EnterTournament(ctx, entry)
			require.NoError(t, err)
		}
		for _, id := range []string{ownerID, friendID} {
			require.Eventually(t, func() bool {
				req := connect.NewRequest(&v1.CheckInTournamentRequest{TournamentId: cupID, PlayerUuid: id})
				req.Header().Set("Authorization", "Bearer "+token)
				_, err := client.CheckInTournament(ctx, req)
				return err == nil
			}, time.Second, 20*time.Millisecond)
		}
		finished := make(chan error, 1)
		go func() { finished <- tournament.Run(ctx, service.log) }()
		defer func() {
			stop()
			require.NoError(t, <-finished)
		}()
		status := func(firstWins int32) bool {
			res, err := client.GetTournament(ctx, connect.NewRequest(&v1.GetTournamentRequest{TournamentId: cupID}))
			if err != nil {
				return false
			}
			matches := res.Msg.GetTournament().GetMatches()
			return len(matches) == 1 && matches[0].FirstWins == firstWins &&
				matches[0].Status == v1.TournamentMatchStatus_TOURNAMENT_MATCH_STATUS_READY
		}
		require.Eventually(t, func() bool { return status(0) }, 7*time.Second, 25*time.Millisecond)
		report := func(cr *api.MinecraftServer, duration int64, players []*v1.PlayerRef) {
			claims := platform.Claims{Role: "server", Subject: "server:" + cr.Name, ServerUID: string(cr.UID)}
			err := service.admitMatch(ctx, claims, &v1.MatchResultEvent{ServerId: cr.Name, At: timestamppb.Now(),
				Result: &v1.MatchResult{ResultId: "verified-game", GameType: "duels", Mode: "casual", DurationSeconds: duration,
					Participants: players, Winners: players[:1],
					Stats: map[string]*v1.StatDeltas{ownerID: {Deltas: map[string]int64{"wins": 1, "games_played": 1}}},
				}})
			require.NoError(t, err)
		}
		players := []*v1.PlayerRef{{Uuid: ownerID}, {Uuid: friendID}}
		report(short, 3, players)
		require.Eventually(t, func() bool { return status(1) }, 5*time.Second, 25*time.Millisecond)
		report(eligible, 60, players[:1])
		report(eligible, 60, []*v1.PlayerRef{players[0], players[0]})
		require.True(t, status(1))
		require.Empty(t, shared)
		count, err := service.VerifiedGamesPlayed(ctx, ownerID)
		require.NoError(t, err)
		require.Zero(t, count)
		boardRequest := connect.NewRequest(&v1.GetProgressionLeaderboardRequest{GameType: "duels", StatKey: "wins"})
		board, err := progress.GetProgressionLeaderboard(ctx, boardRequest)
		require.NoError(t, err)
		require.Empty(t, board.Msg.Entries)
		profileRequest := connect.NewRequest(&v1.GetProgressionProfileRequest{PlayerUuid: ownerID})
		_, err = progress.GetProgressionProfile(ctx, profileRequest)
		require.Equal(t, connect.CodeNotFound, connect.CodeOf(err))

		report(eligible, 60, players)
		select {
		case id := <-shared:
			require.Equal(t, eligible.Name, id)
		case <-time.After(5 * time.Second):
			t.Fatal("qualified arena result not published")
		}
		count, err = service.VerifiedGamesPlayed(ctx, ownerID)
		require.NoError(t, err)
		require.EqualValues(t, 1, count)
		board, err = progress.GetProgressionLeaderboard(ctx, boardRequest)
		require.NoError(t, err)
		require.Len(t, board.Msg.Entries, 1)
		require.EqualValues(t, 1, board.Msg.Entries[0].Value)
		profile, err := progress.GetProgressionProfile(ctx, profileRequest)
		require.NoError(t, err)
		require.Len(t, profile.Msg.Profile.Games, 1)
		require.EqualValues(t, 1, profile.Msg.Profile.Games[0].Lifetime["current_winstreak"])
		require.NotEmpty(t, profile.Msg.Profile.Achievements)
	})
}
