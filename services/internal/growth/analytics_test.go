package growth

import (
	"strings"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestAnalyticsRollupsAndPresence(t *testing.T) {
	eachStore(t, func(t *testing.T, db Store) {
		ctx := t.Context()
		start := time.Date(2026, 10, 1, 0, 0, 0, 0, time.UTC)
		now := start.AddDate(0, 0, 35)
		s := testService(t, db, DefaultConfig(), Dependencies{GameType: func(server string) string {
			if server == "game" {
				return "skywars"
			}
			return ""
		}}, &now)
		events := []event{
			{ID: "firstA", Kind: "session_start", Player: firstPlayer, At: start},
			{ID: "firstB", Kind: "session_start", Player: secondPlayer, At: start},
			{ID: "returnA1", Kind: "activity", Player: firstPlayer, At: start.AddDate(0, 0, 1)},
			{ID: "returnB7", Kind: "activity", Player: secondPlayer, At: start.AddDate(0, 0, 7)},
			{ID: "returnB30", Kind: "activity", Player: secondPlayer, At: start.AddDate(0, 0, 30)},
			{ID: "checkout", Kind: "checkout", Player: firstPlayer, At: start},
			{ID: "purchase", Kind: "purchase", Player: firstPlayer, At: start, Product: "glow", Currency: "usd", Gross: 1000},
			{ID: "refund", Kind: "refund", Player: firstPlayer, At: start, Product: "glow", Currency: "usd", Refund: 200},
			{ID: "vote", Kind: "vote", Player: firstPlayer, At: start},
			{ID: "referral", Kind: "referral", Player: firstPlayer, At: start},
		}
		if err := db.update(ctx, "", func(tx transaction) error {
			for _, e := range events {
				for range 2 {
					if err := tx.record(e); err != nil {
						return err
					}
				}
			}
			return nil
		}); err != nil {
			t.Fatal(err)
		}
		d := start.AddDate(0, 0, 34).Add(24*time.Hour - 10*time.Second)
		session := &v1.PlayerLocation{SessionId: "20000000-0000-4000-8000-000000000001", Player: &v1.PlayerRef{Uuid: thirdPlayer},
			SessionStartedAt: timestamppb.New(d), ServerId: "game"}
		for _, e := range []struct {
			at  time.Time
			loc *v1.PlayerLocation
		}{
			{d, session}, {d.Add(19 * time.Second), session}, {d.Add(19 * time.Second), session}, {d.Add(25 * time.Second), nil},
		} {
			now = e.at
			if err := s.observePresence(ctx, thirdPlayer, e.loc, e.at); err != nil {
				t.Fatal(err)
			}
		}
		r, err := db.report(ctx, start, day(now).AddDate(0, 0, 1), day(now))
		if err != nil {
			t.Fatal(err)
		}
		a := r.days[0]
		if a.Dau != 2 || a.FirstSeen != 2 || a.D1Retention == nil || a.GetD1Retention() != .5 ||
			a.D7Retention == nil || a.GetD7Retention() != .5 || a.D30Retention == nil || a.GetD30Retention() != .5 ||
			a.PayingPlayers != 1 || a.CheckoutPlayers != 1 || a.Votes != 1 || a.Referrals != 1 {
			t.Fatalf("unexpected first-day analytics: %v", a)
		}
		current := r.days[len(r.days)-1]
		if current.Dau != 1 || current.Wau != 2 || current.Mau != 2 || r.days[len(r.days)-2].GameJoinPlayers != 1 {
			t.Fatalf("unexpected current-day analytics: %v", current)
		}
		if len(r.revenue) != 1 || r.revenue[0].NetRevenuePerDauMinor != 400 || r.revenue[0].PurchaseCount != 1 {
			t.Fatalf("unexpected revenue: %v", r.revenue)
		}
		if len(r.games) != 1 || r.games[0].Seconds != 25 {
			t.Fatalf("unexpected playtime: %v", r.games)
		}
	})
}

func TestPostgresCapturesCommittedEconomyEvents(t *testing.T) {
	db := postgresStore(t)
	ctx := t.Context()
	if _, err := economy.NewPostgresStore(ctx, db.pool); err != nil {
		t.Fatal(err)
	}
	if err := db.BindEconomy(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.BindEconomy(ctx); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Add(time.Minute)
	s := testService(t, db, DefaultConfig(), Dependencies{}, &now)
	tx, err := db.pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, "INSERT INTO economy_accounts(player_uuid) VALUES ($1)", firstPlayer); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(ctx, `INSERT INTO economy_operations VALUES ($1,'checkout-url:foobar','receipt','"https://example.com"')`, firstPlayer); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(ctx, `INSERT INTO economy_purchases(id,player_uuid,purchased_at,data) VALUES($1,$2,$3,$4)`,
		secondPlayer, firstPlayer, now, `{"product_id":"glow","real_money":{"amount_minor":1200,"currency":"usd"}}`); err != nil {
		t.Fatal(err)
	}
	if s.deliver(ctx) {
		t.Fatal("consumer saw uncommitted economy writes")
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := db.pool.Exec(ctx, `UPDATE economy_purchases SET data=data || '{"refunded_minor":150}'::jsonb WHERE id=$1`, secondPlayer); err != nil {
		t.Fatal(err)
	}
	drain(t, s)
	r, err := db.report(ctx, day(now), day(now).AddDate(0, 0, 1), day(now))
	if err != nil || len(r.revenue) != 1 || r.revenue[0].GrossMinor != 1200 || r.revenue[0].RefundedMinor != 150 ||
		r.days[0].CheckoutPlayers != 1 || r.days[0].PayingPlayers != 1 {
		t.Fatalf("economy rollup: %+v, %v", r, err)
	}
	var remaining int
	if err := db.pool.QueryRow(ctx, "SELECT count(*) FROM growth_outbox").Scan(&remaining); err != nil || remaining != 0 {
		t.Fatalf("unconsumed events: %d, %v", remaining, err)
	}
}

func TestRollupTimezones(t *testing.T) {
	dateAt := time.Date(2026, 12, 1, 23, 30, 0, 0, time.FixedZone("west", -5*3600))
	if got := date(dateAt); !strings.HasSuffix(got, "-02") {
		t.Fatalf("non-UTC day: %s", got)
	}
}
