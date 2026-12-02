package tournaments

import (
	"context"
	"encoding/json"
	"slices"
	"time"

	"connectrpc.com/connect"
	"github.com/jackc/pgx/v5"
)

type cupIndex struct {
	public, active bool
	host, funder   string
	created        int64
}

func (c cup) terminal() bool {
	return c.Tournament.Status == complete || c.Tournament.Status == canceled
}

func (s *memoryStore) indexCup(key string, c cup) {
	s.cups[key] = cupIndex{c.Tournament != nil, c.Tournament != nil && !c.terminal(), c.Host, c.Funder, c.CreatedAt}
	delete(s.work, key)
	delete(s.closed, key)
	switch {
	case c.Tournament == nil:
		return
	case len(c.Outbox) != 0 || c.Tournament.Status == running:
		s.work[key] = 0
	case !c.terminal():
		s.work[key] = c.Tournament.Rules.GetStartsAt().GetSeconds()
	default:
		at := c.ClosedAt
		if at == 0 {
			at = c.Tournament.Rules.GetStartsAt().GetSeconds()
		}
		s.closed[key] = at
	}
}

func indexKeys(index map[string]int64, after string, at int64, limit int) []string {
	keys := make([]string, 0, limit)
	for key, instant := range index {
		if key > after && instant <= at {
			keys = append(keys, key)
		}
	}
	slices.Sort(keys)
	return keys[:min(limit, len(keys))]
}

func (s *memoryStore) cupWork(_ context.Context, at time.Time, after string, limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return indexKeys(s.work, after, at.Unix(), limit), nil
}

func (s *memoryStore) cupRetention(_ context.Context, at time.Time, limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return indexKeys(s.closed, "", at.Unix(), limit), nil
}

func (s *postgresStore) cupWork(ctx context.Context, at time.Time, after string, limit int) ([]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT key FROM tournament_documents WHERE cup_work_at <= $1
		AND key COLLATE "C" > $2 ORDER BY key COLLATE "C" LIMIT $3`, at.Unix(), after, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *postgresStore) cupRetention(ctx context.Context, at time.Time, limit int) ([]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT key FROM tournament_documents WHERE cup_closed_at <= $1
		ORDER BY cup_closed_at LIMIT $2`, at.Unix(), limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *memoryStore) createCup(_ context.Context, key string, c cup, cfg Config) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.documents[key] != nil {
		return duplicateCup()
	}
	var active, daily, funded int
	since := c.CreatedAt - int64((24*time.Hour)/time.Second)
	for _, other := range s.cups {
		if c.Community && other.host == c.Host {
			if other.active {
				active++
			}
			if other.created > since {
				daily++
			}
		}
		if c.Funder != "" && other.funder == c.Funder && other.created > since {
			funded++
		}
	}
	if err := checkCupLimits(cfg, active, daily, funded); err != nil {
		return err
	}
	data, err := json.Marshal(c)
	if err == nil {
		s.indexCup(key, c)
		s.documents[key] = data
	}
	return err
}

func (s *postgresStore) createCup(ctx context.Context, key string, c cup, cfg Config) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		// Acquire one lock per principal so concurrent creates with distinct
		// IDs see the same quota, then serialize writers for the chosen ID.
		if err := lockDocument(ctx, tx, "creator:"+c.Creator); err != nil {
			return err
		}
		if err := lockDocument(ctx, tx, key); err != nil {
			return err
		}
		var exists bool
		if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM tournament_documents WHERE key=$1)", key).Scan(&exists); err != nil {
			return err
		}
		if exists {
			return duplicateCup()
		}
		var active, daily, funded int
		since := c.CreatedAt - int64((24*time.Hour)/time.Second)
		if c.Community {
			err := tx.QueryRow(ctx, `SELECT count(*) FILTER (WHERE body ? 'Tournament' AND COALESCE(cup_state,0) NOT IN (4,5)),
				count(*) FILTER (WHERE (body->>'CreatedAt')::bigint > $2)
				FROM tournament_documents WHERE body ? 'Host' AND body->>'Host' = $1`, c.Host, since).Scan(&active, &daily)
			if err != nil {
				return err
			}
		}
		if c.Funder != "" {
			err := tx.QueryRow(ctx, `SELECT count(*) FROM tournament_documents WHERE body ? 'Funder' AND body->>'Funder' = $1
				AND (body->>'CreatedAt')::bigint > $2`, c.Funder, since).Scan(&funded)
			if err != nil {
				return err
			}
		}
		if err := checkCupLimits(cfg, active, daily, funded); err != nil {
			return err
		}
		data, err := json.Marshal(c)
		if err != nil {
			return err
		}
		_, err = tx.Exec(ctx, "INSERT INTO tournament_documents(key,body) VALUES ($1,$2)", key, data)
		return err
	})
}

func duplicateCup() error {
	return errRPC(connect.CodeAlreadyExists, "this tournament ID is already in use")
}

func checkCupLimits(cfg Config, active, daily, funded int) error {
	switch {
	case active >= cfg.CommunityActive:
		return errRPC(connect.CodeResourceExhausted, "the creator has reached the active community cup limit")
	case daily >= cfg.CommunityDaily:
		return errRPC(connect.CodeResourceExhausted, "the creator has reached the daily community cup limit")
	case funded >= cfg.FundedDaily:
		return errRPC(connect.CodeResourceExhausted, "the creator has reached the daily funded cup limit")
	default:
		return nil
	}
}
