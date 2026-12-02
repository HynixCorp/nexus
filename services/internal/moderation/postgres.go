package moderation

import (
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// Migrations contains the goose-compatible moderation schema in migrations/.
// Apply it alongside the control-plane migration or use a dedicated goose version table.
//
//go:embed migrations/*.sql
var Migrations embed.FS

// PostgresStore persists moderation data in the control plane's Postgres database.
type PostgresStore struct {
	pool *pgxpool.Pool
}

// NewPostgresStore applies the moderation schema and uses the existing pool.
// Goose tracks these migrations separately from the main control-plane schema.
func NewPostgresStore(ctx context.Context, pool *pgxpool.Pool) (*PostgresStore, error) {
	files, err := fs.Sub(Migrations, "migrations")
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
		goose.WithTableName("goose_moderation_version"), goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply moderation migrations: %w", err)
	}
	return &PostgresStore{pool: pool}, nil
}

type postgresTx struct{ pgx.Tx }

func (s *PostgresStore) Transact(ctx context.Context, apply func(Transaction) error) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error { return apply(postgresTx{tx}) })
}

const punishmentColumns = `id::text, player_uuid::text, kind, server_id, reason, evidence, issued_by,
	issued_at, expires_at, revoked_at, revoked_by, revoke_reason, ip_hash IS NOT NULL`

const activePredicate = `kind IN (1,2,3,4) AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > $4)`

func (s postgresTx) InsertPunishment(ctx context.Context, p *v1.Punishment, hash string, issuer rank) error {
	_, err := s.Exec(ctx, `INSERT INTO moderation_punishments
		(id, player_uuid, kind, server_id, reason, evidence, issued_by, issued_at, expires_at, ip_hash, issuer_rank)
		VALUES ($1::text::uuid,$2::text::uuid,$3,$4,$5,$6,$7,$8,$9,NULLIF($10,''),$11)`,
		p.Id, p.PlayerUuid, int32(p.Kind), p.ServerId, p.Reason, p.Evidence, p.IssuedBy, p.IssuedAt.AsTime(), asTime(p.ExpiresAt), hash, int16(issuer))
	return err
}

func (s postgresTx) Revoke(ctx context.Context, sel Selection, actor, reason string, now time.Time, actorRank rank) ([]*v1.Punishment, error) {
	kind := int32(sel.Kind)
	rows, err := s.Query(ctx, `UPDATE moderation_punishments
		SET revoked_at=$4, revoked_by=$5, revoke_reason=$6
		WHERE `+activePredicate+` AND
			(id=NULLIF($1,'')::uuid OR ($1='' AND player_uuid=NULLIF($2,'')::uuid AND server_id=$3
			AND (($7 IN (1,2) AND kind IN (1,2)) OR ($7 IN (3,4) AND kind IN (3,4)))))
		RETURNING `+punishmentColumns+`, issuer_rank`, sel.ID, sel.Player, sel.Server, now, actor, reason, kind)
	found, err := collect(rows, err, func(row pgx.CollectableRow) (*v1.Punishment, error) {
		var issuer int16
		p, err := readPunishment(row, &issuer)
		if err == nil && actorRank < rank(issuer) {
			return nil, higherIssuer()
		}
		return p, err
	})
	if err == nil && len(found) == 0 {
		return nil, ErrNotFound
	}
	sortPunishments(found)
	return found, err
}

func (s *PostgresStore) Active(ctx context.Context, player, hash, server string, now time.Time) ([]activePunishment, error) {
	rows, err := s.pool.Query(ctx, `SELECT `+punishmentColumns+`, issuer_rank FROM moderation_punishments
		WHERE `+activePredicate+` AND (player_uuid=NULLIF($1,'')::uuid OR ip_hash=NULLIF($2,''))
		  AND ($3='' OR server_id='' OR server_id=$3) ORDER BY id DESC`, player, hash, server, now)
	return collect(rows, err, func(row pgx.CollectableRow) (activePunishment, error) {
		var issuer int16
		p, err := readPunishment(row, &issuer)
		return activePunishment{p, rank(issuer)}, err
	})
}

func (s *PostgresStore) History(ctx context.Context, player string, page Page) ([]*v1.Punishment, error) {
	rows, err := s.pool.Query(ctx, `SELECT `+punishmentColumns+`, issuer_rank FROM moderation_punishments
		WHERE player_uuid=$1::text::uuid AND ($2='' OR id < NULLIF($2,'')::uuid) ORDER BY id DESC LIMIT $3`, player, page.Before, page.Limit)
	return collect(rows, err, scanPunishment)
}

func scanPunishment(row pgx.CollectableRow) (*v1.Punishment, error) {
	var issuer int16
	p, err := readPunishment(row, &issuer)
	p.IssuerRank = int32(issuer)
	return p, err
}

func readPunishment(row pgx.Row, extra ...any) (*v1.Punishment, error) {
	var issued time.Time
	var expires, revoked *time.Time
	var kind int32
	p := new(v1.Punishment)
	fields := []any{&p.Id, &p.PlayerUuid, &kind, &p.ServerId, &p.Reason, &p.Evidence, &p.IssuedBy,
		&issued, &expires, &revoked, &p.RevokedBy, &p.RevokeReason, &p.MatchesIp}
	err := row.Scan(append(fields, extra...)...)
	p.Kind, p.IssuedAt, p.ExpiresAt, p.RevokedAt = v1.PunishmentKind(kind), timestamppb.New(issued), timestamp(expires), timestamp(revoked)
	return p, err
}

func (s *PostgresStore) ObserveIP(ctx context.Context, player, hash string, now time.Time) error {
	_, err := s.pool.Exec(ctx, `INSERT INTO moderation_ip_observations (player_uuid,ip_hash,last_seen) VALUES ($1::text::uuid,$2,$3)
		ON CONFLICT (player_uuid,ip_hash) DO UPDATE SET last_seen=greatest(moderation_ip_observations.last_seen,EXCLUDED.last_seen)`, player, hash, now)
	return err
}

func (s *PostgresStore) PruneIP(ctx context.Context, before time.Time) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM moderation_ip_observations WHERE last_seen < $1`, before)
	return err
}

func (s *PostgresStore) Alts(ctx context.Context, player string, since time.Time, limit int) ([]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT DISTINCT other.player_uuid::text AS account
		FROM moderation_ip_observations subject
		JOIN moderation_ip_observations other USING (ip_hash)
		WHERE subject.player_uuid=$1::text::uuid AND other.player_uuid<>$1::text::uuid AND subject.last_seen >= $2 AND other.last_seen >= $2
		ORDER BY account LIMIT $3`, player, since, limit)
	return collect(rows, err, pgx.RowTo[string])
}

const reportColumns = `id::text, reporter_uuid::text, target_uuid::text, category, message, server_id, chat_context,
	state, created_at, claimed_by, claimed_at, resolved_by, resolved_at, resolution, notes`

// reportLockClass namespaces the per-reporter advisory lock in the two-key lock space.
const reportLockClass int32 = 1308925203

func (s postgresTx) InsertReport(ctx context.Context, r *v1.Report, policy ReportPolicy) error {
	if policy.limited() || policy.deduplicated() {
		if err := s.checkReportPolicy(ctx, r, policy); err != nil {
			return err
		}
	}
	_, err := s.Exec(ctx, `INSERT INTO moderation_reports
		(id,reporter_uuid,target_uuid,category,message,server_id,chat_context,state,created_at)
		VALUES ($1::text::uuid,$2::text::uuid,$3::text::uuid,$4,$5,$6,COALESCE($7,'[]'::jsonb),$8,$9)`, r.Id, r.ReporterUuid, r.TargetUuid, int32(r.Category), r.Message,
		r.ServerId, r.ChatContext, int32(r.State), r.CreatedAt.AsTime())
	return err
}

// checkReportPolicy serializes one reporter's submissions until commit, then counts
// their recent reports. Without the lock two concurrent requests could both pass.
func (s postgresTx) checkReportPolicy(ctx context.Context, r *v1.Report, policy ReportPolicy) error {
	if _, err := s.Exec(ctx, `SELECT pg_advisory_xact_lock($1::integer, hashtext($2::text))`, reportLockClass, r.ReporterUuid); err != nil {
		return err
	}
	created := r.CreatedAt.AsTime()
	var recent int
	var duplicate bool
	err := s.QueryRow(ctx, `SELECT count(*) FILTER (WHERE created_at > $2),
			COALESCE(bool_or(created_at > $3 AND target_uuid=$4::text::uuid AND server_id=$5 AND category=$6), false)
		FROM moderation_reports
		WHERE reporter_uuid=$1::text::uuid AND created_at > LEAST($2::timestamptz, $3::timestamptz)`,
		r.ReporterUuid, created.Add(-policy.Window), created.Add(-policy.DuplicateWindow),
		r.TargetUuid, r.ServerId, int32(r.Category)).Scan(&recent, &duplicate)
	switch {
	case err != nil:
		return err
	case policy.deduplicated() && duplicate:
		return ErrReportDuplicate
	case policy.limited() && recent >= policy.Limit:
		return ErrReportLimited
	default:
		return nil
	}
}

func (s postgresTx) ChangeReport(ctx context.Context, id string, state v1.ReportState, actor, resolution string, admin bool, now time.Time) (*v1.Report, error) {
	row := s.QueryRow(ctx, `UPDATE moderation_reports SET state=$2,
			claimed_by=CASE WHEN $2=2 THEN $3 ELSE claimed_by END,
			claimed_at=CASE WHEN $2=2 THEN $4 ELSE claimed_at END,
			resolved_by=CASE WHEN $2=3 THEN $3 ELSE resolved_by END,
			resolved_at=CASE WHEN $2=3 THEN $4 ELSE resolved_at END,
			resolution=CASE WHEN $2=3 THEN $5 ELSE resolution END
		WHERE id=$1::text::uuid AND (($2=2 AND state=1) OR ($2=3 AND state<>3 AND ($6 OR claimed_by=$3)))
		RETURNING `+reportColumns, id, int32(state), actor, now, resolution, admin)
	report, err := scanReport(row)
	if errors.Is(err, pgx.ErrNoRows) {
		var exists bool
		if err := s.QueryRow(ctx, `SELECT EXISTS (SELECT FROM moderation_reports WHERE id=$1::text::uuid)`, id).Scan(&exists); err != nil {
			return nil, err
		}
		if exists {
			return nil, ErrConflict
		}
		return nil, ErrNotFound
	}
	return report, err
}

func (s *PostgresStore) Reports(ctx context.Context, f ReportFilter, page Page) ([]*v1.Report, error) {
	rows, err := s.pool.Query(ctx, `SELECT `+reportColumns+` FROM moderation_reports WHERE ($1='' OR id=NULLIF($1,'')::uuid)
		AND ($2=0 OR state=$2) AND ($3='' OR id < NULLIF($3,'')::uuid)
		AND ($5='' OR target_uuid=NULLIF($5,'')::uuid) AND ($6='' OR server_id=$6)
		AND (NOT $7 OR starts_with(message, $8)) ORDER BY id DESC LIMIT $4`,
		f.ID, int32(f.State), page.Before, page.Limit, f.Target, f.Server, f.GuardOnly, guardTag)
	return collect(rows, err, func(row pgx.CollectableRow) (*v1.Report, error) { return scanReport(row) })
}

func scanReport(row pgx.Row) (*v1.Report, error) {
	var created time.Time
	var claimed, resolved *time.Time
	var category, state int32
	r := new(v1.Report)
	err := row.Scan(&r.Id, &r.ReporterUuid, &r.TargetUuid, &category, &r.Message, &r.ServerId,
		&r.ChatContext, &state, &created, &r.ClaimedBy, &claimed, &r.ResolvedBy, &resolved, &r.Resolution, &r.Notes)
	r.Category, r.State = v1.ReportCategory(category), v1.ReportState(state)
	r.CreatedAt, r.ClaimedAt, r.ResolvedAt = timestamppb.New(created), timestamp(claimed), timestamp(resolved)
	return r, err
}

func (s postgresTx) AppendAudit(ctx context.Context, entry Audit) error {
	_, err := s.Exec(ctx, `INSERT INTO moderation_audit (at,principal,actor,action,target,result,detail) VALUES ($1,$2,$3,$4,$5,$6,$7)`,
		entry.At, entry.Principal, entry.Actor, entry.Action, entry.Target, entry.Result, entry.Detail)
	return err
}

func (s postgresTx) Enqueue(ctx context.Context, event Event) error {
	_, err := s.Exec(ctx, `INSERT INTO moderation_outbox (subject,payload) VALUES ($1,$2)`, event.Subject, event.Data)
	return err
}

func (s *PostgresStore) Deliver(ctx context.Context, send func(Event) error) (bool, error) {
	delivered := false
	err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		var id int64
		var event Event
		err := tx.QueryRow(ctx, `SELECT id,subject,payload FROM moderation_outbox
			ORDER BY id LIMIT 1 FOR UPDATE`).Scan(&id, &event.Subject, &event.Data)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		if err := send(event); err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `DELETE FROM moderation_outbox WHERE id=$1`, id)
		delivered = err == nil
		return err
	})
	return delivered && err == nil, err
}

func collect[T any](rows pgx.Rows, err error, scan pgx.RowToFunc[T]) ([]T, error) {
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, scan)
}

func asTime(ts *timestamppb.Timestamp) *time.Time {
	if ts == nil {
		return nil
	}
	t := ts.AsTime()
	return &t
}

func timestamp(t *time.Time) *timestamppb.Timestamp {
	if t == nil {
		return nil
	}
	return timestamppb.New(*t)
}
