package growth

import (
	"cmp"
	"context"
	"maps"
	"slices"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/proto"
)

type report struct {
	days    []*v1.GrowthAnalyticsDay
	revenue []*v1.GrowthRevenueDay
	games   []*v1.GrowthGamePlaytime
}

func count(ok bool) int64 {
	if ok {
		return 1
	}
	return 0
}

func isActivity(kind string) bool {
	switch kind {
	case "session_start", "session_end", "activity", "game_join":
		return true
	}
	return false
}

func (r *report) finalize() {
	dau := make(map[string]int64, len(r.days))
	for _, d := range r.days {
		dau[d.Day] = d.Dau
	}
	for _, v := range r.revenue {
		if n := dau[v.Day]; n > 0 {
			v.NetRevenuePerDauMinor = float64(v.GrossMinor-v.RefundedMinor) / float64(n)
		}
	}
}

const dailyActivitySQL = `
WITH dates AS (
	SELECT $1::date+n AS day FROM generate_series(0, $2::date-$1::date-1) n
            WHERE NOT EXISTS (SELECT 1 FROM growth_activity_daily archived WHERE archived.day=$1::date+n)
), daily AS (
	SELECT day, count(*) FILTER (WHERE active) dau, count(*) FILTER (WHERE joined) joins,
		count(*) FILTER (WHERE checkout) checkouts, count(*) FILTER (WHERE paid) payers,
		sum(votes)::bigint votes, sum(referrals)::bigint referrals
	FROM growth_activity WHERE day >= $1 AND day < $2 GROUP BY day
), cohorts AS (
	SELECT f.day,count(*) size, count(d1.player)::float8/count(*) d1, count(d7.player)::float8/count(*) d7,
		count(d30.player)::float8/count(*) d30
	FROM growth_first_activity f
	LEFT JOIN growth_activity d1 ON d1.day=f.day+1 AND d1.player=f.player AND d1.active
	LEFT JOIN growth_activity d7 ON d7.day=f.day+7 AND d7.player=f.player AND d7.active
	LEFT JOIN growth_activity d30 ON d30.day=f.day+30 AND d30.player=f.player AND d30.active
	WHERE f.day >= $1 AND f.day < $2 GROUP BY f.day
)
SELECT d.day, coalesce(a.dau,0), rolling.wau, rolling.mau, coalesce(c.size,0),
	CASE WHEN d.day+1 < $3::date THEN c.d1 END,
	CASE WHEN d.day+7 < $3::date THEN c.d7 END,
	CASE WHEN d.day+30 < $3::date THEN c.d30 END,
	coalesce(a.checkouts,0), coalesce(a.payers,0), coalesce(a.votes,0), coalesce(a.referrals,0), coalesce(a.joins,0)
FROM dates d LEFT JOIN daily a USING(day) LEFT JOIN cohorts c USING(day)
CROSS JOIN LATERAL (
	SELECT count(DISTINCT player) FILTER (WHERE day >= d.day-6) wau, count(DISTINCT player) mau
	FROM growth_activity WHERE day BETWEEN d.day-29 AND d.day AND active
) rolling`

func (s *PostgresStore) report(ctx context.Context, from, until, today time.Time) (*report, error) {
	result := new(report)
	err := pgx.BeginTxFunc(ctx, s.pool, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly}, func(tx pgx.Tx) error {
		rows, err := tx.Query(ctx, dailyActivitySQL+`
            UNION ALL SELECT * FROM growth_activity_daily WHERE day >= $1 AND day < $2
            ORDER BY 1`, from, until, today)
		if err != nil {
			return err
		}
		result.days, err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.GrowthAnalyticsDay, error) {
			d := new(v1.GrowthAnalyticsDay)
			var stamp time.Time
			err := row.Scan(&stamp, &d.Dau, &d.Wau, &d.Mau, &d.FirstSeen, &d.D1Retention,
				&d.D7Retention, &d.D30Retention, &d.CheckoutPlayers, &d.PayingPlayers, &d.Votes, &d.Referrals, &d.GameJoinPlayers)
			d.Day = date(stamp)
			return d, err
		})
		if err != nil {
			return err
		}
		rows, err = tx.Query(ctx, `SELECT to_char(day,'YYYY-MM-DD'),product,currency,gross,refunds,purchases
			FROM growth_revenue WHERE day >= $1::date AND day < $2::date ORDER BY day,product,currency`, from, until)
		if err != nil {
			return err
		}
		result.revenue, err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.GrowthRevenueDay, error) {
			r := new(v1.GrowthRevenueDay)
			return r, row.Scan(&r.Day, &r.ProductId, &r.Currency, &r.GrossMinor, &r.RefundedMinor, &r.PurchaseCount)
		})
		if err != nil {
			return err
		}
		rows, err = tx.Query(ctx, `SELECT game,sum(seconds)::bigint total FROM growth_playtime
			WHERE day >= $1::date AND day < $2::date GROUP BY game ORDER BY total DESC,game LIMIT 20`, from, until)
		if err != nil {
			return err
		}
		result.games, err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.GrowthGamePlaytime, error) {
			g := new(v1.GrowthGamePlaytime)
			return g, row.Scan(&g.GameType, &g.Seconds)
		})
		return err
	})
	result.finalize()
	return result, err
}

func (s *MemoryStore) report(_ context.Context, from, until, today time.Time) (*report, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.memoryTx.report(from, until, today), nil
}

func (tx memoryTx) report(from, until, today time.Time) *report {
	type set map[string]bool
	active, paid, checkout, joins := map[string]set{}, map[string]set{}, map[string]set{}, map[string]set{}
	votes, referrals, games := map[string]int64{}, map[string]int64{}, map[string]int64{}
	type revenueKey struct{ day, product, currency string }
	revenue := map[revenueKey]*v1.GrowthRevenueDay{}
	add := func(index map[string]set, day, player string) {
		if index[day] == nil {
			index[day] = make(set)
		}
		index[day][player] = true
	}
	for _, e := range slices.AppendSeq(slices.Collect(maps.Values(tx.events)), maps.Values(tx.totals)) {
		d := date(e.At)
		if isActivity(e.Kind) {
			add(active, d, e.Player)
		}
		if e.At.Before(from) || !e.At.Before(until) {
			continue
		}
		switch e.Kind {
		case "game_join":
			add(joins, d, e.Player)
		case "checkout":
			add(checkout, d, e.Player)
		case "vote":
			votes[d]++
		case "referral":
			referrals[d]++
		case "playtime":
			games[e.Game] += e.Seconds
		case "purchase", "refund":
			if e.Currency == "" {
				continue
			}
			key := revenueKey{d, e.Product, e.Currency}
			if revenue[key] == nil {
				revenue[key] = &v1.GrowthRevenueDay{Day: d, ProductId: e.Product, Currency: e.Currency}
			}
			row := revenue[key]
			row.GrossMinor += e.Gross
			row.RefundedMinor += e.Refund
			if e.Kind == "purchase" {
				row.PurchaseCount += max(1, e.Purchases)
				if e.Player != "" {
					add(paid, d, e.Player)
				}
			}
		}
	}
	cohorts := make(map[string][]string)
	for player, first := range tx.first {
		if !first.IsZero() {
			d := date(first)
			cohorts[d] = append(cohorts[d], player)
		}
	}
	r := new(report)
	for t := from; t.Before(until); t = t.AddDate(0, 0, 1) {
		d := date(t)
		if archived, found := tx.archive[d]; found {
			r.days = append(r.days, proto.CloneOf(archived))
			continue
		}
		weekly, monthly := make(set), make(set)
		for age := range 30 {
			for p := range active[date(t.AddDate(0, 0, -age))] {
				monthly[p] = true
				if age < 7 {
					weekly[p] = true
				}
			}
		}
		cohort := cohorts[d]
		retained := func(age int) *float64 {
			future := t.AddDate(0, 0, age)
			if !future.Before(today) || len(cohort) == 0 {
				return nil
			}
			var matches int64
			for _, p := range cohort {
				matches += count(active[date(future)][p])
			}
			value := float64(matches) / float64(len(cohort))
			return &value
		}
		r.days = append(r.days, &v1.GrowthAnalyticsDay{Day: d, Dau: int64(len(active[d])), Wau: int64(len(weekly)),
			Mau: int64(len(monthly)), FirstSeen: int64(len(cohort)), D1Retention: retained(1), D7Retention: retained(7),
			D30Retention: retained(30), CheckoutPlayers: int64(len(checkout[d])), PayingPlayers: int64(len(paid[d])),
			Votes: votes[d], Referrals: referrals[d], GameJoinPlayers: int64(len(joins[d]))})
	}
	for _, row := range revenue {
		r.revenue = append(r.revenue, row)
	}
	slices.SortFunc(r.revenue, func(a, b *v1.GrowthRevenueDay) int {
		return cmp.Or(cmp.Compare(a.Day, b.Day), cmp.Compare(a.ProductId, b.ProductId), cmp.Compare(a.Currency, b.Currency))
	})
	for game, seconds := range games {
		r.games = append(r.games, &v1.GrowthGamePlaytime{GameType: game, Seconds: seconds})
	}
	slices.SortFunc(r.games, func(a, b *v1.GrowthGamePlaytime) int {
		return cmp.Or(cmp.Compare(b.Seconds, a.Seconds), cmp.Compare(a.GameType, b.GameType))
	})
	r.games = r.games[:min(20, len(r.games))]
	r.finalize()
	return r
}
