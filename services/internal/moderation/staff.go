package moderation

import (
	"context"
	"errors"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func (s *service) ExtendPunishment(ctx context.Context, req *connect.Request[v1.ExtendPunishmentRequest]) (*connect.Response[v1.ExtendPunishmentResponse], error) {
	r := req.Msg
	id, err := parseID(r.PunishmentId)
	if err != nil {
		return nil, err
	}
	now := s.now().UTC()
	if r.ExpiresAt == nil || r.ExpiresAt.CheckValid() != nil || !r.ExpiresAt.AsTime().After(now) ||
		r.ExpiresAt.AsTime().After(now.Add(3650*24*time.Hour)) || !validateText(r.Reason, 1024, true) {
		return nil, invalid("a future expiry within 10 years and an extension reason of at most 1024 bytes are required")
	}
	who, level := caller(ctx), s.actorRank(ctx)
	who.detail = r.Reason
	ctx = context.WithValue(ctx, identityKey{}, who)
	targetID, err := s.store.PunishmentPlayer(ctx, id)
	if err != nil {
		return nil, err
	}
	target, err := s.playerRank(ctx, targetID)
	if err != nil {
		return nil, err
	}
	if err := outranked(level, target); err != nil {
		return nil, err
	}
	var punishment *v1.Punishment
	expiry := r.ExpiresAt.AsTime().Truncate(time.Microsecond)
	err = s.store.Transact(ctx, func(tx Transaction) error {
		var changed bool
		var err error
		punishment, changed, err = tx.Extend(ctx, id, now, expiry, level, who.delegatedPlayer())
		if err != nil || !changed {
			return err
		}
		if err := emitPunishment(ctx, tx, punishment); err != nil {
			return err
		}
		return tx.AppendAudit(ctx, who.audit(now, "ok"))
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.ExtendPunishmentResponse{Punishment: punishment}), nil
}

func extend(p *v1.Punishment, level, issuer rank, strict bool, now, until time.Time) (bool, error) {
	if p.ExpiresAt == nil || !active(p, now) {
		return false, rpcError(connect.CodeFailedPrecondition, "only active temporary punishments can be extended")
	}
	if level < issuer {
		return false, higherIssuer()
	}
	if strict && p.MatchesIp && level < seniorModeratorRank {
		return false, rpcError(connect.CodePermissionDenied, "extending an IP-linked punishment requires the senior_moderator role or higher")
	}
	if until.Equal(p.ExpiresAt.AsTime()) {
		return false, nil
	}
	if until.Before(p.ExpiresAt.AsTime()) {
		return false, invalid("the new expiry must be later than the current expiry")
	}
	p.ExpiresAt = timestamppb.New(until)
	p.IssuerRank = int32(max(level, issuer))
	return true, nil
}

func (s *memoryData) Extend(_ context.Context, id string, now, until time.Time, level rank, strict bool) (*v1.Punishment, bool, error) {
	record, ok := s.punishments[id]
	if !ok {
		return nil, false, ErrNotFound
	}
	p := proto.CloneOf(record.record)
	p.IssuerRank = int32(record.issuer)
	changed, err := extend(p, level, record.issuer, strict, now, until)
	if changed {
		record.record, record.issuer = p, rank(p.IssuerRank)
		s.punishments[id] = record
	}
	return proto.CloneOf(p), changed, err
}

func (s postgresTx) Extend(ctx context.Context, id string, now, until time.Time, level rank, strict bool) (*v1.Punishment, bool, error) {
	var issuer int16
	p, err := readPunishment(s.QueryRow(ctx, `SELECT `+punishmentColumns+`, issuer_rank FROM moderation_punishments
		WHERE id=$1::text::uuid FOR UPDATE`, id), &issuer)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, false, ErrNotFound
	}
	if err != nil {
		return nil, false, err
	}
	p.IssuerRank = int32(issuer)
	changed, err := extend(p, level, rank(issuer), strict, now, until)
	if err == nil && changed {
		_, err = s.Exec(ctx, `UPDATE moderation_punishments SET expires_at=$2, issuer_rank=$3 WHERE id=$1::text::uuid`,
			id, until, int16(p.IssuerRank))
	}
	return p, changed, err
}

func (s *service) AddReportNote(ctx context.Context, req *connect.Request[v1.AddReportNoteRequest]) (*connect.Response[v1.AddReportNoteResponse], error) {
	r := req.Msg
	id, err := parseID(r.ReportId)
	if err != nil {
		return nil, err
	}
	if !validateText(r.Message, 1024, true) {
		return nil, invalid("a note of at most 1024 bytes is required")
	}
	now := s.now().UTC()
	note := &v1.ReportNote{Actor: caller(ctx).actor, At: timestamppb.New(now), Message: r.Message}
	var report *v1.Report
	err = s.mutate(ctx, now, func(tx Transaction) error {
		var err error
		report, err = tx.AddReportNote(ctx, id, note, s.actorRank(ctx) >= adminRank)
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.AddReportNoteResponse{Report: report}), nil
}

func addNote(report *v1.Report, note *v1.ReportNote, admin bool) error {
	if report.State == v1.ReportState_REPORT_STATE_RESOLVED || !admin && report.ClaimedBy != note.Actor {
		return ErrConflict
	}
	if len(report.Notes) >= 50 {
		return rpcError(connect.CodeResourceExhausted, "the report already has 50 notes")
	}
	report.Notes = append(report.Notes, note)
	return nil
}

func (s *memoryData) AddReportNote(_ context.Context, id string, note *v1.ReportNote, admin bool) (*v1.Report, error) {
	report, ok := s.reports[id]
	if !ok {
		return nil, ErrNotFound
	}
	report = proto.CloneOf(report)
	if err := addNote(report, note, admin); err != nil {
		return nil, err
	}
	s.reports[id] = report
	return proto.CloneOf(report), nil
}

func (s postgresTx) AddReportNote(ctx context.Context, id string, note *v1.ReportNote, admin bool) (*v1.Report, error) {
	report, err := scanReport(s.QueryRow(ctx, `SELECT `+reportColumns+` FROM moderation_reports WHERE id=$1::text::uuid FOR UPDATE`, id))
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	if err := addNote(report, note, admin); err != nil {
		return nil, err
	}
	_, err = s.Exec(ctx, `UPDATE moderation_reports SET notes=$2 WHERE id=$1::text::uuid`, id, report.Notes)
	return report, err
}

func (s *MemoryStore) PunishmentPlayer(_ context.Context, id string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	record, ok := s.punishments[id]
	if !ok {
		return "", ErrNotFound
	}
	return record.record.PlayerUuid, nil
}

func (s *PostgresStore) PunishmentPlayer(ctx context.Context, id string) (string, error) {
	var player string
	err := s.pool.QueryRow(ctx, `SELECT player_uuid::text FROM moderation_punishments WHERE id=$1::text::uuid`, id).Scan(&player)
	if errors.Is(err, pgx.ErrNoRows) {
		err = ErrNotFound
	}
	return player, err
}

func (s *MemoryStore) StaffAudit(_ context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var entries []*v1.StaffAuditEntry
	for i := len(s.audit) - 1; i >= 0 && len(entries) < 101; i-- {
		a := s.audit[i]
		if q.Actor != "" && q.Actor != a.Actor && q.Actor != a.Principal ||
			q.Target != "" && q.Target != a.Target || q.Action != "" && q.Action != a.Action {
			continue
		}
		entries = append(entries, &v1.StaffAuditEntry{At: timestamppb.New(a.At), Actor: a.Actor, Principal: a.Principal,
			Action: a.Action, Target: a.Target, Result: a.Result, Detail: a.Detail})
	}
	return entries, nil
}

func (s *PostgresStore) StaffAudit(ctx context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	rows, err := s.pool.Query(ctx, `SELECT at, actor, principal, action, target, result, detail FROM moderation_audit
		WHERE ($1='' OR actor=$1 OR principal=$1) AND ($2='' OR target=$2) AND ($3='' OR action=$3)
		ORDER BY id DESC LIMIT 101`, q.Actor, q.Target, q.Action)
	return collect(rows, err, func(row pgx.CollectableRow) (*v1.StaffAuditEntry, error) {
		var at time.Time
		a := new(v1.StaffAuditEntry)
		err := row.Scan(&at, &a.Actor, &a.Principal, &a.Action, &a.Target, &a.Result, &a.Detail)
		a.At = timestamppb.New(at)
		return a, err
	})
}
