package progression

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestParkourBestTimeBoard(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s, _, now := testService(t, store, nil)
		*now = now.UTC().Truncate(24 * time.Hour).Add(24*time.Hour - 10*time.Second)
		const course = "spring-2026"
		beforeMidnight := *now
		record := func(id, course string, elapsed int64, finish time.Time) error {
			ctx := context.WithValue(t.Context(), callerKey{}, caller{role: "lobby", player: id})
			_, err := s.RecordParkourTime(ctx, connect.NewRequest(&v1.RecordParkourTimeRequest{
				Player: &v1.PlayerRef{Uuid: id, Name: "Runner"}, CourseId: course, ElapsedMs: elapsed,
				FinishedAt: timestamppb.New(finish),
			}))
			return err
		}
		query := func(course string, period v1.ProgressionPeriod) *v1.GetProgressionLeaderboardResponse {
			response, err := s.GetProgressionLeaderboard(as(t, "lobby"), connect.NewRequest(&v1.GetProgressionLeaderboardRequest{
				Period: period, GameType: "parkour", StatKey: "best_time_ms", Mode: course, Limit: 2, ActorUuid: alice,
			}))
			require.NoError(t, err)
			return response.Msg
		}
		for _, tc := range []struct {
			id, course string
			elapsed    int64
		}{
			{alice, course, 3500}, {alice, course, 4000}, {bob, course, 2000},
			{alice, course, 2500}, {alice, course, 2500}, {carol, course, 2000},
			{alice, "another-course", 800},
		} {
			require.NoError(t, record(tc.id, tc.course, tc.elapsed, beforeMidnight))
		}
		for _, period := range []v1.ProgressionPeriod{daily, weekly, monthly, seasonal, allTime} {
			response := query(course, period)
			require.Len(t, response.Entries, 2)
			require.Equal(t, bob, response.Entries[0].Player.Uuid)
			require.Equal(t, carol, response.Entries[1].Player.Uuid)
			require.Equal(t, int64(2000), response.Entries[0].Value)
			require.Equal(t, int64(2500), response.MyRank.Value)
			require.Equal(t, int64(3), response.MyRank.Rank)
		}
		require.Equal(t, int64(800), query("another-course", allTime).Entries[0].Value)

		*now = now.Add(15 * time.Second)
		require.NoError(t, record(alice, course, 2500, beforeMidnight))
		require.Empty(t, query(course, daily).Entries, "a retry stays in the original UTC day")
		require.NoError(t, record(alice, course, 3300, *now))
		require.Equal(t, int64(3300), query(course, daily).Entries[0].Value)
		require.Equal(t, int64(2500), query(course, allTime).MyRank.Value)
		require.NoError(t, record(alice, course, 1900, *now))
		require.Equal(t, alice, query(course, allTime).Entries[0].Player.Uuid)
		require.Equal(t, int64(1900), query(course, daily).MyRank.Value)

		for _, bad := range []struct {
			course  string
			elapsed int64
			finish  time.Time
		}{
			{"bad:course", 1, *now}, {course, 0, *now}, {course, -1, *now},
			{course, 1, now.Add(-2 * time.Minute)}, {course, 1, now.Add(time.Minute)},
		} {
			require.Equal(t, connect.CodeInvalidArgument, connect.CodeOf(record(alice, bad.course, bad.elapsed, bad.finish)))
		}

		// A game result cannot supply the reserved course score even if it
		// names the lobby's game and course.
		spoof := duel(*now, "spoof", course, bob, alice, map[string]int64{"best_time_ms": -1, parkourKey(course): -1})
		spoof.Result.GameType = parkourGame
		require.NoError(t, s.Ingest(t.Context(), spoof, false))
		require.Equal(t, alice, query(course, allTime).Entries[0].Player.Uuid)

		_, err := s.SetProgressionPrivacy(as(t, "lobby"), connect.NewRequest(&v1.SetProgressionPrivacyRequest{
			ActorUuid: alice, Private: true,
		}))
		require.NoError(t, err)
		response := query(course, allTime)
		require.Equal(t, bob, response.Entries[0].Player.Uuid)
		require.Equal(t, int64(1), response.MyRank.Rank)

		_, err = s.ResetProgression(as(t, "admin"), connect.NewRequest(&v1.ResetProgressionRequest{
			PlayerUuid: alice, Reason: "test reset", IdempotencyKey: "parkour-reset",
		}))
		require.NoError(t, err)
		require.Nil(t, query(course, allTime).MyRank)
	})
}

func TestRecordParkourTimeRequiresCurrentLobbyAndPlayer(t *testing.T) {
	s, _, now := testService(t, NewMemoryStore(), nil)
	public, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	for _, tc := range []struct {
		name, role string
		bound      bool
		guard      testGuard
		want       connect.Code
	}{
		{name: "current lobby for present player", role: "lobby", bound: true, guard: testGuard{current: true, present: alice}},
		{name: "different player", role: "lobby", bound: true, guard: testGuard{current: true, present: bob}, want: connect.CodePermissionDenied},
		{name: "stale lobby", role: "lobby", bound: true, guard: testGuard{current: false, present: alice}, want: connect.CodeUnauthenticated},
		{name: "unbound legacy lobby", role: "lobby", guard: testGuard{current: true, present: alice}, want: connect.CodePermissionDenied},
		{name: "game workload", role: "server", bound: true, guard: testGuard{current: true, present: alice}, want: connect.CodePermissionDenied},
		{name: "proxy", role: "proxy", guard: testGuard{current: true, present: alice}, want: connect.CodePermissionDenied},
		{name: "anonymous", guard: testGuard{current: true, present: alice}, want: connect.CodePermissionDenied},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, handler := s.Handler(public, tc.guard, true, nil)
			server := httptest.NewServer(handler)
			t.Cleanup(server.Close)
			client := nexusv1connect.NewProgressionServiceClient(server.Client(), server.URL)
			req := connect.NewRequest(&v1.RecordParkourTimeRequest{
				Player: &v1.PlayerRef{Uuid: alice}, CourseId: "lobby", ElapsedMs: 2500,
				FinishedAt: timestamppb.New(*now),
			})
			if tc.role != "" {
				subject := "server:lobby"
				if tc.role == "proxy" {
					subject = "proxy:test"
				}
				claims := platform.Claims{Role: tc.role, Subject: subject, IssuedAt: now.Unix(), ExpiresAt: now.Add(time.Hour).Unix()}
				if tc.bound {
					claims.ServerUID = "47d08bdd-a967-4f73-8d24-6c48b16f43a4"
				}
				token, err := platform.SignToken(private, claims)
				require.NoError(t, err)
				req.Header().Set("Authorization", "Bearer "+token)
			}
			_, err := client.RecordParkourTime(t.Context(), req)
			if tc.want != 0 {
				require.Equal(t, tc.want, connect.CodeOf(err), err)
			} else {
				require.NoError(t, err)
			}
		})
	}
}
