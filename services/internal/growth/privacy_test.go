package growth

import (
	"crypto/ed25519"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

func TestGrowthAnalyticsRetention(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := day(time.Now())
		cfg := DefaultConfig()
		cfg.AnalyticsRetentionDays = 60
		s := testService(t, db, cfg, Dependencies{}, &now)
		old := now.AddDate(0, 0, -61)
		boundary := old.AddDate(0, 0, 1)
		events := []event{
			{ID: "session-start:old", Player: firstPlayer, At: old, Kind: "session_start"},
			{ID: "checkout:old", Player: firstPlayer, At: old, Kind: "checkout"},
			{ID: "purchase:old", Player: firstPlayer, At: old, Kind: "purchase", Gross: 100, Currency: "usd", Product: "test"},
			{ID: "playtime:old", Player: firstPlayer, At: old, Kind: "playtime", Game: "bridge", Seconds: 120},
			{ID: "activity:boundary", Player: firstPlayer, At: boundary, Kind: "activity"},
			{ID: "activity:d30", Player: firstPlayer, At: old.AddDate(0, 0, 30), Kind: "activity"},
			{ID: "activity:now", Player: secondPlayer, At: now, Kind: "activity"},
		}
		require.NoError(t, db.update(ctx, "", func(tx transaction) error {
			for _, e := range events {
				if err := tx.record(e); err != nil {
					return err
				}
			}
			return tx.put("daily:"+firstPlayer+":"+date(old), dailyClaim{Day: date(old), Coins: 10})
		}))
		until := now.AddDate(0, 0, 1)
		readReport := func() *v1.GetGrowthAnalyticsResponse {
			r, err := db.report(ctx, old, until, now)
			require.NoError(t, err)
			return &v1.GetGrowthAnalyticsResponse{Days: r.days, Revenue: r.revenue, TopGames: r.games}
		}
		before := readReport()
		require.Equal(t, float64(1), before.Days[0].GetD30Retention())
		require.EqualValues(t, 1, before.Days[0].GetCheckoutPlayers())
		require.EqualValues(t, 1, before.Days[0].GetPayingPlayers())
		require.EqualValues(t, 1, before.Days[29].GetMau())
		for range 2 {
			require.NoError(t, s.purgeAnalytics(ctx))
			require.True(t, proto.Equal(before, readReport()))
		}
		require.NoError(t, db.update(ctx, "", func(tx transaction) error {
			var claim dailyClaim
			found, err := tx.get("daily:"+firstPlayer+":"+date(old), &claim)
			require.False(t, found)
			require.NoError(t, err)
			accepted, err := tx.recordOnce(event{ID: "late-checkout", Player: firstPlayer, At: old, Kind: "checkout"})
			require.False(t, accepted)
			return err
		}))
		switch concrete := db.(type) {
		case *MemoryStore:
			require.NotContains(t, concrete.events, "checkout:old")
			require.Contains(t, concrete.events, "activity:boundary")
		case *PostgresStore:
			var rows, ids int
			require.NoError(t, concrete.pool.QueryRow(ctx, "SELECT count(*) FROM growth_activity WHERE day < $1::date", boundary).Scan(&rows))
			require.NoError(t, concrete.pool.QueryRow(ctx, "SELECT count(*) FROM growth_event_ids WHERE day < $1::date", boundary).Scan(&ids))
			require.Zero(t, rows)
			require.Zero(t, ids)
		}
		now = now.AddDate(0, 0, 1)
		require.NoError(t, s.purgeAnalytics(ctx))
		require.True(t, proto.Equal(before, readReport()))
	})
}

func TestDeleteGrowthPlayerData(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		now := day(time.Now())
		s := testService(t, db, DefaultConfig(), Dependencies{}, &now)
		own, theirs := "referral:"+firstPlayer, "referral:"+secondPlayer
		fact := event{ID: "checkout:queued", Kind: "checkout", Player: firstPlayer, At: now}
		require.NoError(t, db.update(ctx, "", func(tx transaction) error {
			for key, value := range map[string]any{
				own: referral{Referrer: thirdPlayer}, theirs: referral{Referrer: firstPlayer},
				"referral:" + thirdPlayer:      referral{Referrer: secondPlayer},
				pendingReferral + secondPlayer: true, "referral-code:" + firstPlayer: "our-code",
				"referral-owner:our-code": firstPlayer, "referral-cap:" + firstPlayer: referralCap{Lifetime: 2},
				presenceKey + firstPlayer: presence{}, "votes:" + firstPlayer: voting{Streak: 3},
				"votes:" + secondPlayer: voting{Streak: 5}, "vote-party": voteParty{Count: 3,
					Voters: map[string]bool{firstPlayer: true, secondPlayer: true}},
				"daily:" + firstPlayer: dailyClaim{Day: date(now)}, "daily:" + firstPlayer + ":" + date(now): dailyClaim{Day: date(now)},
				"discord-player:" + firstPlayer: discordPreferences{ID: "12345"},
				"discord-link:12345":            firstPlayer, "discord-managed:12345": "678",
			} {
				require.NoError(t, tx.put(key, value))
			}
			for _, e := range []event{
				{ID: "activity:one", Player: firstPlayer, At: now, Kind: "activity"},
				{ID: "activity:two", Player: secondPlayer, At: now, Kind: "activity"},
				{ID: "purchase:one", Player: firstPlayer, At: now, Kind: "purchase", Currency: "usd", Product: "test", Gross: 250},
				{ID: "vote:one", Player: firstPlayer, At: now, Kind: "vote"},
				{ID: theirs, Player: secondPlayer, At: now, Kind: "referral"},
			} {
				require.NoError(t, tx.record(e))
			}
			require.NoError(t, enqueue(tx, "economy", fact.ID, firstPlayer, fact, now.Add(-time.Second)))
			return enqueue(tx, "reward", theirs+":new", secondPlayer, nil, now)
		}))
		leased, err := db.take(ctx, now)
		require.NoError(t, err)
		require.Equal(t, fact.ID, leased.ID)

		pub, private, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		_, handler := s.Handler(pub)
		server := httptest.NewServer(handler)
		t.Cleanup(server.Close)
		client := nexusv1connect.NewGrowthServiceClient(server.Client(), server.URL)
		for _, tc := range []struct {
			name, role, subject, player string
			code                        connect.Code
		}{
			{"anonymous", "", "", firstPlayer, connect.CodeUnauthenticated},
			{"lobby", "lobby", "server:one", firstPlayer, connect.CodePermissionDenied},
			{"invalid UUID", "admin", "admin:test", "bad", connect.CodeInvalidArgument},
			{"operator", "admin", "admin:test", firstPlayer, 0},
			{"operator retry", "admin", "admin:test", firstPlayer, 0},
		} {
			t.Run(tc.name, func(t *testing.T) {
				req := connect.NewRequest(&v1.DeleteGrowthPlayerDataRequest{PlayerUuid: tc.player})
				if tc.role != "" {
					token, err := platform.SignToken(private, platform.Claims{Role: tc.role, Subject: tc.subject})
					require.NoError(t, err)
					req.Header().Set("Authorization", "Bearer "+token)
				}
				res, err := client.DeleteGrowthPlayerData(ctx, req)
				if tc.code != 0 {
					require.Equal(t, tc.code, connect.CodeOf(err), err)
					return
				}
				require.NoError(t, err)
				require.Equal(t, firstPlayer, res.Msg.PlayerUuid)
			})
		}
		require.NoError(t, s.dispatch(ctx, *leased))
		report, err := db.report(ctx, now, now.AddDate(0, 0, 1), now)
		require.NoError(t, err)
		require.EqualValues(t, 1, report.days[0].Dau)
		require.Zero(t, report.days[0].CheckoutPlayers)
		require.Zero(t, report.days[0].PayingPlayers)
		require.Zero(t, report.days[0].Votes)
		require.Zero(t, report.days[0].Referrals)
		require.Len(t, report.revenue, 1)
		require.EqualValues(t, 250, report.revenue[0].GrossMinor)
		require.NoError(t, db.update(ctx, "", func(tx transaction) error {
			for _, key := range []string{own, theirs, pendingReferral + secondPlayer, "votes:" + firstPlayer,
				"referral-owner:our-code", presenceKey + firstPlayer, "discord-link:12345", "discord-managed:12345",
				"daily:" + firstPlayer + ":" + date(now)} {
				var value any
				found, err := tx.get(key, &value)
				require.NoError(t, err)
				require.False(t, found, key)
			}
			other, err := read[voting](tx, "votes:"+secondPlayer)
			require.NoError(t, err)
			require.EqualValues(t, 5, other.Streak)
			party, err := read[voteParty](tx, "vote-party")
			require.NoError(t, err)
			require.Equal(t, map[string]bool{secondPlayer: true}, party.Voters)
			pending, err := tx.pending(theirs + ":new")
			require.NoError(t, err)
			require.False(t, pending)
			return nil
		}))
	})
}
