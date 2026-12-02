package progression

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"slices"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func rankedReviewer(ctx context.Context, required roles.Rank) (string, error) {
	who, _ := ctx.Value(callerKey{}).(caller)
	if who.role == "web" && who.staffRank >= required {
		return "player:" + who.player, nil
	}
	return administrator(ctx)
}

func (s *Service) ListRankedReviews(ctx context.Context, req *connect.Request[v1.ListRankedReviewsRequest]) (*connect.Response[v1.ListRankedReviewsResponse], error) {
	r := req.Msg
	required := roles.Admin
	if r.PlayerUuid != "" {
		required = roles.Moderator
	}
	if _, err := rankedReviewer(ctx, required); err != nil {
		return nil, err
	}
	player := r.PlayerUuid
	if player != "" {
		var err error
		player, err = playerID(player)
		if err != nil {
			return nil, err
		}
	}
	if token := r.PageToken; token != "" {
		if len(token) != 64 {
			return nil, invalid("invalid page token")
		}
		if _, err := hex.DecodeString(token); err != nil {
			return nil, invalid("invalid page token")
		}
	}
	const pageSize = 20
	out := &v1.ListRankedReviewsResponse{}
	err := s.store.read(ctx, func(tx transaction) error {
		var documents []document
		var err error
		if pg, ok := tx.(postgresTx); ok {
			rows, queryErr := pg.tx.Query(ctx, `SELECT id,data FROM progression_documents
				WHERE kind='rank-review' AND player='' AND id>$1 AND data->>'Decision'=''
				AND ($2='' OR (data->'Match'->'Participants') ? $2)
				ORDER BY id LIMIT $3`, r.PageToken, player, pageSize+1)
			if queryErr != nil {
				return queryErr
			}
			documents, err = pgx.CollectRows(rows, pgx.RowToStructByPos[document])
		} else {
			documents, err = tx.list("rank-review", "")
		}
		if err != nil {
			return err
		}
		var last string
		for _, row := range documents {
			var h rankedReview
			if row.ID <= r.PageToken {
				continue
			}
			if err := json.Unmarshal(row.Data, &h); err != nil {
				return err
			}
			_, participated := h.Match.Participants[player]
			if h.Decision != "" || player != "" && !participated {
				continue
			}
			if len(out.Holds) == pageSize {
				out.NextPageToken = last
				break
			}
			out.Holds = append(out.Holds, &v1.RankedReviewHold{ServerId: h.ServerID, ResultId: h.ResultID,
				FlaggedPlayerUuid: h.Flagged, Game: h.Match.Game, Mode: h.Match.Mode, PlayedAt: timestamppb.New(h.Match.At)})
			last = row.ID
		}
		return nil
	})
	return respond(out, err)
}

// StaffAudit reads finalized ranked reviews for the admin staff audit view.
func (s *Service) StaffAudit(ctx context.Context, q *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error) {
	var entries []*v1.StaffAuditEntry
	err := s.store.read(ctx, func(tx transaction) error {
		var records []document
		var err error
		if pg, ok := tx.(postgresTx); ok {
			rows, queryErr := pg.tx.Query(ctx, `SELECT id,data FROM progression_documents
				WHERE kind='rank-review' AND player='' AND data->>'Decision'<>''
				AND ($1='' OR data->>'Actor'=$1) AND ($2='' OR data->>'ResultID'=$2) AND ($3='' OR data->>'Decision'=$3)
				ORDER BY (data->>'ReviewedAt')::timestamptz DESC, id LIMIT 101`, q.Actor, q.Target, q.Action)
			if queryErr != nil {
				return queryErr
			}
			records, err = pgx.CollectRows(rows, pgx.RowToStructByPos[document])
		} else {
			records, err = tx.list("rank-review", "")
		}
		if err != nil {
			return err
		}
		for _, row := range records {
			var h rankedReview
			if err := json.Unmarshal(row.Data, &h); err != nil {
				return err
			}
			if h.Decision != "" && (q.Actor == "" || h.Actor == q.Actor) &&
				(q.Target == "" || h.ResultID == q.Target) && (q.Action == "" || h.Decision == q.Action) {
				entries = append(entries, &v1.StaffAuditEntry{At: timestamppb.New(h.ReviewedAt), Actor: h.Actor, Action: h.Decision,
					Target: h.ResultID, Result: "ok", Detail: h.Reason})
			}
		}
		return nil
	})
	slices.SortStableFunc(entries, func(a, b *v1.StaffAuditEntry) int { return b.At.AsTime().Compare(a.At.AsTime()) })
	return entries[:min(len(entries), 101)], err
}
