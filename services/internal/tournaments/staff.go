package tournaments

import (
	"context"
	"encoding/json"
	"slices"
	"strings"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// StaffAudit reads cup and seasonal staff actions, including retained cup audit trails.
func (s *Service) StaffAudit(ctx context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	return s.db.staffAudit(ctx, q)
}

func (s *memoryStore) staffAudit(_ context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var entries []*v1.StaffAuditEntry
	for key, data := range s.documents {
		_, id, _ := strings.Cut(key, ":")
		if q.Target != "" && id != q.Target {
			continue
		}
		var document struct{ Audit []auditEntry }
		if err := json.Unmarshal(data, &document); err != nil {
			return nil, err
		}
		for _, a := range document.Audit {
			if (q.Actor == "" || a.Actor == q.Actor || a.Player == q.Actor) && (q.Action == "" || a.Action == q.Action) {
				entries = append(entries, tournamentAuditEntry(id, a))
			}
		}
	}
	slices.SortStableFunc(entries, func(a, b *v1.StaffAuditEntry) int { return b.At.AsTime().Compare(a.At.AsTime()) })
	return entries[:min(len(entries), 101)], nil
}

func (s *postgresStore) staffAudit(ctx context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	rows, err := s.pool.Query(ctx, `SELECT split_part(key, ':', 2), entry FROM tournament_documents,
		LATERAL jsonb_array_elements(body->'Audit') WITH ORDINALITY AS audit(entry, ordinal)
		WHERE ($1='' OR entry->>'Actor'=$1 OR entry->>'Player'=$1)
		AND ($2='' OR key IN ('cup:' || $2, 'event:' || $2)) AND ($3='' OR entry->>'Action'=$3)
		ORDER BY (entry->>'At')::timestamptz DESC, key, ordinal DESC LIMIT 101`, q.Actor, q.Target, q.Action)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (*v1.StaffAuditEntry, error) {
		var id string
		var a auditEntry
		err := row.Scan(&id, &a)
		return tournamentAuditEntry(id, a), err
	})
}

func tournamentAuditEntry(id string, a auditEntry) *v1.StaffAuditEntry {
	detail := a.Reason
	if a.Match != "" {
		detail = "Match " + a.Match + " · " + detail
	}
	return &v1.StaffAuditEntry{At: timestamppb.New(a.At), Actor: a.Actor, Action: a.Action, Target: id, Result: "ok", Detail: detail}
}
