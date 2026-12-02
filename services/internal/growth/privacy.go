package growth

import (
	"context"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
)

// DeleteGrowthPlayerData erases the player's growth records in one transaction.
func (s *Service) DeleteGrowthPlayerData(ctx context.Context, req *connect.Request[v1.DeleteGrowthPlayerDataRequest]) (*connect.Response[v1.DeleteGrowthPlayerDataResponse], error) {
	player := playerID(req.Msg.PlayerUuid)
	if player == "" {
		return nil, s.rpcError(ctx, errInvalid)
	}
	if err := s.db.erase(ctx, player, func(tx transaction, discordID string) error {
		if s.discord.token == "" {
			return tx.remove("discord-managed:" + discordID)
		}
		return s.queueRole(tx, discordID)
	}); err != nil {
		return nil, s.rpcError(ctx, err)
	}
	return connect.NewResponse(&v1.DeleteGrowthPlayerDataResponse{PlayerUuid: player}), nil
}

func (s *Service) purgeAnalytics(ctx context.Context) error {
	today := day(s.now())
	return s.db.purge(ctx, today.AddDate(0, 0, -s.config.AnalyticsRetentionDays), today)
}

// Retention and erasure take the exclusive counterpart to update's shared lock.
// A snapshot can therefore freeze a day's activity before deleting its inputs.
func (s *PostgresStore) privateUpdate(ctx context.Context, change func(postgresTx) error) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(743018004)"); err != nil {
			return err
		}
		return change(postgresTx{Tx: tx, ctx: ctx})
	})
}

func (s *PostgresStore) purge(ctx context.Context, cutoff, today time.Time) error {
	return s.privateUpdate(ctx, func(tx postgresTx) error {
		var previous, oldest *time.Time
		if err := tx.QueryRow(ctx, `SELECT (SELECT cutoff FROM growth_retention),
			(SELECT min(day) FROM growth_activity)`).Scan(&previous, &oldest); err != nil {
			return err
		}
		from := oldest
		if previous != nil {
			if !cutoff.After(*previous) {
				return nil
			}
			start := previous.AddDate(0, 0, 29)
			from = &start
		}
		// The 29 days straddling the cutoff still need older rows for their
		// rolling MAU. Freeze those already mature days before dropping inputs.
		until := cutoff.AddDate(0, 0, 29)
		if from != nil && from.Before(until) {
			if _, err := tx.Exec(ctx, "INSERT INTO growth_activity_daily "+dailyActivitySQL, *from, until, today); err != nil {
				return err
			}
		}
		for _, sql := range []string{
			"DELETE FROM growth_activity WHERE day < $1::date",
			"DELETE FROM growth_event_ids WHERE day < $1::date",
			`DELETE FROM growth_first_activity f WHERE (day < $1::date OR day IS NULL)
				AND NOT EXISTS (SELECT 1 FROM growth_activity a WHERE a.player=f.player AND a.active)`,
			"UPDATE growth_first_activity SET day=NULL WHERE day < $1::date",
			`INSERT INTO growth_retention VALUES (true, $1::date)
				ON CONFLICT (singleton) DO UPDATE SET cutoff=excluded.cutoff`,
		} {
			if _, err := tx.Exec(ctx, sql, cutoff); err != nil {
				return err
			}
		}
		// Daily retries outside the retained history cannot issue a new claim.
		_, err := tx.Exec(ctx, `DELETE FROM growth_state WHERE key >= 'daily:' AND key < 'daily;'
			AND value->>'Day' < to_char($1::date,'YYYY-MM-DD')`, cutoff)
		return err
	})
}

func eraseAccountState(tx transaction, player string, unlink func(transaction, string) error) error {
	code, err := read[string](tx, "referral-code:"+player)
	if err != nil {
		return err
	}
	prefs, err := read[discordPreferences](tx, "discord-player:"+player)
	if err != nil {
		return err
	}
	keys := []string{presenceKey + player, "votes:" + player, "daily:" + player, pendingReferral + player,
		"referral-code:" + player, "referral-cap:" + player, "discord-player:" + player}
	if code != "" {
		keys = append(keys, "referral-owner:"+code)
	}
	if prefs.ID != "" {
		keys = append(keys, "discord-link:"+prefs.ID)
	}
	for _, key := range keys {
		if err := tx.remove(key); err != nil {
			return err
		}
	}
	party, err := read[voteParty](tx, "vote-party")
	if err != nil {
		return err
	}
	if party.Voters[player] {
		delete(party.Voters, player)
		if err := tx.put("vote-party", party); err != nil {
			return err
		}
	}
	if prefs.ID != "" {
		return unlink(tx, prefs.ID)
	}
	return nil
}

func (s *PostgresStore) erase(ctx context.Context, player string, unlink func(transaction, string) error) error {
	return s.privateUpdate(ctx, func(tx postgresTx) error {
		rows, err := tx.Query(ctx, `DELETE FROM growth_state WHERE key >= 'referral:' AND key < 'referral;'
			AND (key='referral:'||$1 OR value->>'Referrer'=$1) RETURNING substring(key from 10)`, player)
		if err != nil {
			return err
		}
		referees, err := pgx.CollectRows(rows, pgx.RowTo[string])
		if err != nil {
			return err
		}
		if err := eraseAccountState(tx, player, unlink); err != nil {
			return err
		}
		referrals, rewardJobs := referralRecords(referees)
		if _, err := tx.Exec(ctx, `WITH removed AS (
			DELETE FROM growth_event_ids WHERE id=ANY($1) RETURNING player, day
		) UPDATE growth_activity a SET referrals=greatest(a.referrals-1,0)
		FROM removed r WHERE a.player=r.player AND a.day=r.day`, referrals); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, "DELETE FROM growth_outbox WHERE id=ANY($1)", rewardJobs); err != nil {
			return err
		}
		for _, referee := range referees {
			if err := tx.remove(pendingReferral + referee); err != nil {
				return err
			}
		}
		for _, sql := range []string{
			"DELETE FROM growth_activity WHERE player=$1::text::uuid",
			"DELETE FROM growth_first_activity WHERE player=$1::text::uuid",
			`WITH removed AS (
				DELETE FROM growth_event_ids WHERE player=$1::text::uuid OR id LIKE 'activity:'||$1||':%'
				RETURNING id
			) DELETE FROM growth_state WHERE key IN (SELECT 'shoutout:'||id FROM removed)`,
			"DELETE FROM growth_outbox WHERE player=$1",
			`DELETE FROM growth_state WHERE key >= 'daily:'||$1||':' AND key < 'daily:'||$1||';'`,
		} {
			if _, err := tx.Exec(ctx, sql, player); err != nil {
				return err
			}
		}
		return nil
	})
}

func referralRecords(referees []string) (events, jobs []string) {
	for _, referee := range referees {
		key := "referral:" + referee
		events = append(events, key)
		jobs = append(jobs, key+":new", key+":invite")
	}
	return events, jobs
}

type aggregateEventKey struct {
	day, kind, game, product, currency string
}

func (tx memoryTx) aggregate(e event) {
	if e.Kind != "playtime" && e.Currency == "" {
		return
	}
	key := aggregateEventKey{date(e.At), e.Kind, e.Game, e.Product, e.Currency}
	total := tx.totals[key]
	total.At, total.Kind, total.Game, total.Product, total.Currency = day(e.At), e.Kind, e.Game, e.Product, e.Currency
	total.Gross += e.Gross
	total.Refund += e.Refund
	total.Seconds += e.Seconds
	total.Purchases += count(e.Kind == "purchase")
	tx.totals[key] = total
}

func (s *MemoryStore) purge(ctx context.Context, cutoff, today time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	if !cutoff.After(s.cutoff) {
		return nil
	}
	var expiredClaims []string
	for key := range s.values {
		if !strings.HasPrefix(key, "daily:") {
			continue
		}
		claim, err := read[dailyClaim](s.memoryTx, key)
		if err != nil {
			return err
		}
		if claim.Day < date(cutoff) {
			expiredClaims = append(expiredClaims, key)
		}
	}
	from, until := s.cutoff.AddDate(0, 0, 29), cutoff.AddDate(0, 0, 29)
	if s.cutoff.IsZero() {
		from = until
		for _, e := range s.events {
			if day(e.At).Before(from) {
				from = day(e.At)
			}
		}
	}
	for _, d := range s.memoryTx.report(from, until, today).days {
		s.archive[d.Day] = d
	}
	active := make(map[string]bool)
	for id, e := range s.events {
		if e.At.Before(cutoff) {
			s.memoryTx.aggregate(e)
			delete(s.events, id)
		} else if isActivity(e.Kind) {
			active[e.Player] = true
		}
	}
	for player, first := range s.first {
		if !active[player] {
			delete(s.first, player)
		} else if first.Before(cutoff) {
			s.first[player] = time.Time{}
		}
	}
	for _, key := range expiredClaims {
		delete(s.values, key)
	}
	s.cutoff = cutoff
	return nil
}

func (s *MemoryStore) erase(ctx context.Context, player string, unlink func(transaction, string) error) error {
	return s.update(ctx, "", func(t transaction) error {
		tx := t.(memoryTx)
		var referees []string
		for key := range tx.values {
			switch {
			case strings.HasPrefix(key, "referral:"):
				state, err := read[referral](tx, key)
				if err != nil {
					return err
				}
				referee := strings.TrimPrefix(key, "referral:")
				if referee == player || state.Referrer == player {
					referees = append(referees, referee)
					delete(tx.values, key)
					delete(tx.values, pendingReferral+referee)
				}
			case strings.HasPrefix(key, "daily:"+player+":"):
				delete(tx.values, key)
			}
		}
		if err := eraseAccountState(tx, player, unlink); err != nil {
			return err
		}
		referrals, rewardJobs := referralRecords(referees)
		for id, job := range tx.jobs {
			if job.Player == player || slices.Contains(rewardJobs, id) {
				delete(tx.jobs, id)
			}
		}
		for id, event := range tx.events {
			if event.Player == player || slices.Contains(referrals, id) {
				tx.aggregate(event)
				delete(tx.events, id)
				delete(tx.values, "shoutout:"+id)
			}
		}
		delete(tx.first, player)
		return nil
	})
}
