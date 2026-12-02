package progression

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// This matches the default JetStream match stream retention. The active
// consumer handles the retained tail, where the game can still earn rewards.
const matchArchiveLag = 7 * 24 * time.Hour

// Version two also fills the streak projection for already-ingested results.
const matchArchiveMigration = "match-archive-v2"

type archiveCursor struct {
	Before time.Time
	LastID string
	Done   bool
}

type archiveMatch struct {
	ID       string
	Document json.RawMessage
}

// RunArchiveBackfill imports older matches from PlayerService's PostgreSQL
// archive. It resumes after failure and exits when the one-time import finishes.
func (s *Service) RunArchiveBackfill(ctx context.Context, pool *pgxpool.Pool, log *slog.Logger) error {
	for ctx.Err() == nil {
		err := s.backfillArchive(ctx, pool, log)
		if err == nil || ctx.Err() != nil {
			return nil
		}
		log.WarnContext(ctx, "progression match archive import will retry", "error", err)
		select {
		case <-ctx.Done():
		case <-time.After(time.Minute):
		}
	}
	return nil
}

func (s *Service) backfillArchive(ctx context.Context, pool *pgxpool.Pool, log *slog.Logger) error {
	var cursor archiveCursor
	err := s.store.write(ctx, func(tx transaction) error {
		var found bool
		var err error
		cursor, found, err = load[archiveCursor](tx, "migration", "", matchArchiveMigration)
		if err != nil || found {
			return err
		}
		cursor.Before = s.now().Add(-matchArchiveLag)
		return save(tx, "migration", "", matchArchiveMigration, cursor)
	})
	if err != nil {
		return err
	}
	for !cursor.Done {
		rows, err := archivedMatches(ctx, pool, cursor.LastID)
		if err != nil {
			return err
		}
		for _, row := range rows {
			if err := s.archivedMatch(ctx, cursor.Before, row, log); err != nil {
				return err
			}
			cursor.LastID = row.ID
		}
		cursor.Done = len(rows) == 0
		if err := s.store.write(ctx, func(tx transaction) error {
			return save(tx, "migration", "", matchArchiveMigration, cursor)
		}); err != nil {
			return err
		}
	}
	return nil
}

func archivedMatches(ctx context.Context, pool *pgxpool.Pool, after string) ([]archiveMatch, error) {
	rows, err := pool.Query(ctx, `SELECT id, document FROM match_results WHERE id>$1 ORDER BY id LIMIT 100`, after)
	if err != nil {
		return nil, fmt.Errorf("read PlayerService match archive: %w", err)
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[archiveMatch])
}

func (s *Service) archivedMatch(ctx context.Context, before time.Time, row archiveMatch, log *slog.Logger) error {
	event := new(v1.MatchResultEvent)
	if err := json.Unmarshal(row.Document, event); err != nil {
		log.WarnContext(ctx, "ignoring malformed archived match", "id", row.ID)
		return nil
	}
	if !event.At.IsValid() {
		return nil
	}
	var err error
	if event.At.AsTime().Before(before) {
		err = s.ingest(ctx, event, false, false)
	}
	if err == nil {
		err = s.seedArchivedStreaks(ctx, event)
	}
	if errors.Is(err, errInvalidMatch) {
		log.WarnContext(ctx, "ignoring invalid archived match", "id", row.ID)
		return nil
	}
	return err
}

func (s *Service) seedArchivedStreaks(ctx context.Context, event *v1.MatchResultEvent) error {
	m, err := parseMatch(event)
	if err != nil {
		return err
	}
	return s.store.write(ctx, func(tx transaction) error {
		receipt, err := tx.get(documentKey{Kind: "match", ID: m.ID})
		if err != nil || string(receipt) != legacyMatchReceipt {
			// Live ingestion still owns any recent result without a receipt
			// and may apply its XP, quests and rank.
			return err
		}
		active, err := seasonAt(tx, m.At)
		if err != nil {
			return err
		}
		var scores []scoreChange
		for id := range m.Participants {
			p, _, err := load[player](tx, "player", id, "")
			if err != nil {
				return err
			}
			if !p.ResetAt.IsZero() && !m.At.After(p.ResetAt) {
				continue
			}
			scores, err = streakMatch(tx, m, active, id, scores)
			if err != nil {
				return err
			}
		}
		if err := changeMatchScores(tx, scores); err != nil {
			return err
		}
		return save(tx, "match", "", m.ID, matchReceiptVersion)
	})
}
