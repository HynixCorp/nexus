package progression

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

//go:embed migrations/*.sql
var migrations embed.FS

type postgresStore struct{ pool *pgxpool.Pool }

// NewPostgresStore applies migrations using progression's dedicated version table.
func NewPostgresStore(ctx context.Context, pool *pgxpool.Pool) (Store, error) {
	files, err := fs.Sub(migrations, "migrations")
	if err != nil {
		return nil, err
	}
	db := stdlib.OpenDBFromPool(pool)
	defer db.Close()
	locker, err := lock.NewPostgresSessionLocker()
	if err != nil {
		return nil, err
	}
	provider, err := goose.NewProvider(goose.DialectPostgres, db, files,
		goose.WithTableName("goose_progression_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply progression migrations: %w", err)
	}
	return postgresStore{pool}, nil
}

type postgresTx struct {
	ctx context.Context
	tx  pgx.Tx
}

func (s postgresStore) read(ctx context.Context, apply func(transaction) error) error {
	opts := pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly}
	return pgx.BeginTxFunc(ctx, s.pool, opts, func(tx pgx.Tx) error { return apply(postgresTx{ctx, tx}) })
}

func (s postgresStore) write(ctx context.Context, apply func(transaction) error) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		// Serialize match, season and claim mutations across replicas. Reads use
		// MVCC and never wait for this lock.
		if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock(1942554357, 1)`); err != nil {
			return err
		}
		return apply(postgresTx{ctx, tx})
	})
}

func (p postgresTx) get(k documentKey) (json.RawMessage, error) {
	var result json.RawMessage
	err := p.tx.QueryRow(p.ctx, `SELECT data FROM progression_documents
		WHERE kind=$1 AND player=$2 AND id=$3`, k.Kind, k.Player, k.ID).Scan(&result)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return result, err
}

func (p postgresTx) put(k documentKey, data json.RawMessage) error {
	_, err := p.tx.Exec(p.ctx, `INSERT INTO progression_documents VALUES ($1,$2,$3,$4)
		ON CONFLICT (kind,player,id) DO UPDATE SET data=EXCLUDED.data`, k.Kind, k.Player, k.ID, data)
	return err
}

func (p postgresTx) list(kind, player string) ([]document, error) {
	rows, err := p.tx.Query(p.ctx, `SELECT id,data FROM progression_documents
		WHERE kind=$1 AND player=$2 ORDER BY id`, kind, player)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[document])
}

func (p postgresTx) reset(player string) error {
	if _, err := p.tx.Exec(p.ctx, `DELETE FROM progression_documents
		WHERE player=$1 AND kind NOT IN ('player','receipt','audit','best-stat-flag')`, player); err != nil {
		return err
	}
	if _, err := p.tx.Exec(p.ctx, `DELETE FROM progression_scores WHERE player=$1`, player); err != nil {
		return err
	}
	_, err := p.tx.Exec(p.ctx, `DELETE FROM progression_streak_outcomes WHERE player=$1`, player)
	return err
}

func (p postgresTx) deleteScore(b board, player string) (bool, error) {
	rows, err := p.tx.Exec(p.ctx, `DELETE FROM progression_scores s WHERE `+boardPredicate+` AND s.player=$6`,
		b.Period, b.Metric, b.Bucket, b.Game, b.Key, player)
	return rows.RowsAffected() > 0, err
}

func (p postgresTx) changeScores(changes []scoreChange) error {
	var additions, replacements, bests []scoreChange
	for _, change := range changes {
		switch change.Aggregation {
		case scoreBest:
			bests = append(bests, change)
		case scoreLatest:
			replacements = append(replacements, change)
		default:
			additions = append(additions, change)
		}
	}
	if err := p.writeScores(additions, scoreSum); err != nil {
		return err
	}
	if err := p.writeScores(replacements, scoreLatest); err != nil {
		return err
	}
	return p.writeScores(bests, scoreBest)
}

func (p postgresTx) writeScores(changes []scoreChange, aggregation scoreAggregation) error {
	// One batched insert per chunk keeps a large game's generic counters from
	// occupying one database round trip per player and stat.
	for chunk := range slices.Chunk(changes, 4096) {
		periods, metrics := make([]int32, 0, len(chunk)), make([]int32, 0, len(chunk))
		buckets, games, keys, players := make([]string, 0, len(chunk)), make([]string, 0, len(chunk)), make([]string, 0, len(chunk)), make([]string, 0, len(chunk))
		values, times := make([]int64, 0, len(chunk)), make([]time.Time, 0, len(chunk))
		for _, c := range chunk {
			periods = append(periods, int32(c.Board.Period))
			metrics = append(metrics, int32(c.Board.Metric))
			buckets = append(buckets, c.Board.Bucket)
			games = append(games, c.Board.Game)
			keys = append(keys, c.Board.Key)
			players = append(players, c.Player)
			values = append(values, c.Value)
			times = append(times, c.At)
		}
		_, err := p.tx.Exec(p.ctx, `INSERT INTO progression_scores AS old
			SELECT * FROM unnest($1::integer[], $2::integer[], $3::text[], $4::text[],
				$5::text[], $6::text[], $7::bigint[], $8::timestamptz[])
			ON CONFLICT (period,metric,bucket,game,key,player) DO UPDATE SET
				value=CASE $9::text
				WHEN 'best' THEN greatest(old.value,EXCLUDED.value)
				WHEN 'latest' THEN CASE WHEN EXCLUDED.at >= old.at THEN EXCLUDED.value ELSE old.value END
				ELSE greatest(-9223372036854775808::numeric,
					least(9223372036854775807::numeric,old.value::numeric+EXCLUDED.value))::bigint END,
				at=greatest(old.at,EXCLUDED.at)`, periods, metrics, buckets, games, keys, players, values, times, string(aggregation))
		if err != nil {
			return err
		}
	}
	return nil
}

const boardPredicate = `s.period=$1 AND s.metric=$2 AND s.bucket=$3 AND s.game=$4 AND s.key=$5`
const joinPlayer = ` JOIN progression_documents p ON p.kind='player' AND p.player=s.player AND p.id='' `
const visible = `NOT (p.data->>'Private')::boolean`

func (p postgresTx) hasScores(b board) (bool, error) {
	var found bool
	err := p.tx.QueryRow(p.ctx, `SELECT EXISTS(SELECT 1 FROM progression_scores s WHERE `+boardPredicate+`)`,
		int32(b.Period), int32(b.Metric), b.Bucket, b.Game, b.Key).Scan(&found)
	return found, err
}

func (p postgresTx) top(b board, limit int) ([]score, error) {
	rows, err := p.tx.Query(p.ctx, `SELECT s.player,p.data->>'Name',s.value
		FROM progression_scores s`+joinPlayer+`WHERE `+boardPredicate+` AND `+visible+
		` ORDER BY s.value DESC,s.player LIMIT $6`, int32(b.Period), int32(b.Metric), b.Bucket, b.Game, b.Key, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (score, error) {
		var value score
		err := row.Scan(&value.Player, &value.Name, &value.Value)
		return value, err
	})
}

func (p postgresTx) myRank(b board, player string) (*score, error) {
	result := &score{Player: player}
	err := p.tx.QueryRow(p.ctx, `WITH own AS (
		SELECT s.value,p.data->>'Name' AS name FROM progression_scores s`+joinPlayer+
		`WHERE `+boardPredicate+` AND s.player=$6
	) SELECT own.name, own.value, 1+(SELECT count(*) FROM progression_scores s`+joinPlayer+
		`WHERE `+boardPredicate+` AND `+visible+` AND
		(s.value>own.value OR (s.value=own.value AND s.player<$6))) FROM own`,
		int32(b.Period), int32(b.Metric), b.Bucket, b.Game, b.Key, player).
		Scan(&result.Name, &result.Value, &result.Rank)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return result, err
}

func (p postgresTx) visibilityRevision() (int64, error) {
	var result int64
	err := p.tx.QueryRow(p.ctx, `SELECT revision FROM progression_visibility WHERE singleton`).Scan(&result)
	return result, err
}

func (p postgresTx) changeVisibility() error {
	_, err := p.tx.Exec(p.ctx, `UPDATE progression_visibility SET revision=revision+1 WHERE singleton`)
	return err
}

func (p postgresTx) enqueue(d delivery, at time.Time) error {
	_, err := p.tx.Exec(p.ctx, `INSERT INTO progression_outbox VALUES ($1,$2,$3,$4)
		ON CONFLICT (id) DO NOTHING`, d.ID, d.Subject, d.Payload, at)
	return err
}

func (s postgresStore) pending(ctx context.Context, now time.Time, limit int) ([]delivery, error) {
	rows, err := s.pool.Query(ctx, `SELECT id,subject,payload FROM progression_outbox
	    WHERE next_attempt<=$1 ORDER BY next_attempt,id LIMIT $2`, now, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[delivery])
}

func (s postgresStore) finish(ctx context.Context, id string, retry time.Time) error {
	if retry.IsZero() {
		_, err := s.pool.Exec(ctx, `DELETE FROM progression_outbox WHERE id=$1`, id)
		return err
	}
	_, err := s.pool.Exec(ctx, `UPDATE progression_outbox SET next_attempt=$2 WHERE id=$1`, id, retry)
	return err
}

func (p postgresTx) keys(kind string, after documentKey, limit int) ([]documentKey, error) {
	rows, err := p.tx.Query(p.ctx, `SELECT kind, player, id FROM progression_documents
		WHERE kind=$1 AND (player,id)>($2,$3) ORDER BY player,id LIMIT $4`,
		kind, after.Player, after.ID, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[documentKey])
}

func (p postgresTx) getPlayers(kind, id string, players []string) (map[string]rank, error) {
	rows, err := p.tx.Query(p.ctx, `SELECT player, data FROM progression_documents
		WHERE kind=$1 AND id=$2 AND player=ANY($3)`, kind, id, players)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make(map[string]rank)
	for rows.Next() {
		var player string
		var state rank
		if err := rows.Scan(&player, &state); err != nil {
			return nil, err
		}
		result[player] = state
	}
	return result, rows.Err()
}
