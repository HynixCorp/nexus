package controlplane

import (
	"cmp"
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"time"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
)

// serverQuery is one catalog page request. Both stores apply the same filters,
// ordering and keyset cursor so a page never requires loading the whole catalog.
type serverQuery struct {
	owner, viewer string
	search        string // lower-cased substring of "<name> <slug> <description>"
	order         string
	publicOnly    bool
	kinds         []v1.ServerKind
	gameTypes     []string
	phases        []v1.ServerPhase
	cursor        *serverCursor
	limit         int
}

// listedServer is a catalog row with the sort position its store assigned.
type listedServer struct {
	record serverRecord
	cursor serverCursor
}

const (
	sqlOnline  = `COALESCE((document->'server'->>'online_players')::int, 0)`
	sqlSeconds = `COALESCE((document->'server'->'created_at'->>'seconds')::bigint, 0)`
	sqlNanos   = `COALESCE((document->'server'->'created_at'->>'nanos')::int, 0)`
	sqlName    = `(lower(COALESCE(document->'server'->>'display_name', '')) COLLATE "C")`
	sqlID      = `(id COLLATE "C")`
)

func (s postgresTx) listServers(q serverQuery) ([]listedServer, error) {
	var where []string
	var args []any
	arg := func(value any) string {
		args = append(args, value)
		return fmt.Sprintf("$%d", len(args))
	}
	where = append(where, `(document->>'deleting') IS NULL`)
	if q.owner != "" {
		where = append(where, "group_id = "+arg(q.owner))
	}
	visibility := `COALESCE((document->'server'->>'visibility')::int, 0)`
	public := fmt.Sprintf("%s = %d", visibility, v1.Visibility_VISIBILITY_PUBLIC)
	if q.publicOnly {
		where = append(where, public)
	}
	if len(q.kinds) > 0 {
		where = append(where, `COALESCE((document->'server'->>'kind')::int, 0) = ANY(`+arg(enumNumbers(q.kinds))+`::int[])`)
	}
	if len(q.gameTypes) > 0 {
		where = append(where, `COALESCE(document->'server'->>'game_type', '') = ANY(`+arg(q.gameTypes)+`::text[])`)
	}
	if len(q.phases) > 0 {
		where = append(where, `COALESCE((document->'server'->>'phase')::int, 0) = ANY(`+arg(enumNumbers(q.phases))+`::int[])`)
	}
	if q.search != "" {
		where = append(where, `position(`+arg(q.search)+` in lower(concat(document->'server'->>'display_name', ' ',`+
			` document->'server'->>'slug', ' ', document->'server'->>'description'))) > 0`)
	}
	if q.viewer != "" {
		viewer := arg(q.viewer)
		where = append(where, `(`+public+` OR group_id = `+viewer+
			` OR EXISTS (SELECT 1 FROM server_members m WHERE m.id = servers.id || ':' || `+viewer+`))`)
	}
	var order string
	switch q.order {
	case "created_desc":
		order = sqlSeconds + " DESC, " + sqlNanos + " DESC, " + sqlID
		if c := q.cursor; c != nil {
			sec, nano, id := arg(c.Sec), arg(c.Nano), arg(c.ID)
			where = append(where, fmt.Sprintf("(%[1]s < %[4]s OR %[1]s = %[4]s AND (%[2]s < %[5]s OR %[2]s = %[5]s AND %[3]s > %[6]s))",
				sqlSeconds, sqlNanos, sqlID, sec, nano, id))
		}
	case "name_asc":
		order = sqlName + ", " + sqlID
		if c := q.cursor; c != nil {
			text, id := arg(c.Text), arg(c.ID)
			where = append(where, fmt.Sprintf("(%[1]s > %[3]s OR %[1]s = %[3]s AND %[2]s > %[4]s)", sqlName, sqlID, text, id))
		}
	default:
		order = sqlOnline + " DESC, " + sqlID
		if c := q.cursor; c != nil {
			count, id := arg(c.Count), arg(c.ID)
			where = append(where, fmt.Sprintf("(%[1]s < %[3]s OR %[1]s = %[3]s AND %[2]s > %[4]s)", sqlOnline, sqlID, count, id))
		}
	}
	query := "SELECT document, " + sqlOnline + ", " + sqlSeconds + ", " + sqlNanos + ", " + sqlName +
		" FROM servers WHERE " + strings.Join(where, " AND ") + " ORDER BY " + order + " LIMIT " + arg(q.limit)
	rows, err := s.tx.Query(s.ctx, query, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(r pgx.CollectableRow) (listedServer, error) {
		var data []byte
		var count, nano int32
		var sec int64
		var name string
		if err := r.Scan(&data, &count, &sec, &nano, &name); err != nil {
			return listedServer{}, err
		}
		var item listedServer
		if err := json.Unmarshal(data, &item.record); err != nil {
			return item, err
		}
		// The cursor uses the store's own sort key so the next page resumes exactly here.
		item.cursor = serverCursor{Order: q.order, ID: item.record.Server.Id}
		switch q.order {
		case "created_desc":
			item.cursor.Sec, item.cursor.Nano = sec, nano
		case "name_asc":
			item.cursor.Text = name
		default:
			item.cursor.Count = count
		}
		return item, nil
	})
}

func enumNumbers[T ~int32](values []T) []int32 {
	numbers := make([]int32, len(values))
	for i, value := range values {
		numbers[i] = int32(value)
	}
	return numbers
}

func (s memoryTx) listServers(q serverQuery) ([]listedServer, error) {
	records, err := scan[serverRecord](s, servers, q.owner)
	if err != nil {
		return nil, err
	}
	var matched []listedServer
	for _, row := range records {
		v := row.value.Server
		position := cursorFor(v, q.order)
		if row.value.Deleting || q.publicOnly && v.Visibility != v1.Visibility_VISIBILITY_PUBLIC ||
			len(q.kinds) > 0 && !slices.Contains(q.kinds, v.Kind) ||
			len(q.gameTypes) > 0 && !slices.Contains(q.gameTypes, v.GameType) ||
			len(q.phases) > 0 && !slices.Contains(q.phases, v.Phase) ||
			q.search != "" && !strings.Contains(strings.ToLower(v.DisplayName+" "+v.Slug+" "+v.Description), q.search) ||
			q.cursor != nil && compareCursor(position, *q.cursor) <= 0 {
			continue
		}
		if q.viewer != "" && v.Visibility != v1.Visibility_VISIBILITY_PUBLIC && v.OwnerUuid != q.viewer {
			if _, member := s.data[serverMembers][memberKey(v.Id, q.viewer)]; !member {
				continue
			}
		}
		matched = append(matched, listedServer{record: row.value, cursor: position})
	}
	slices.SortFunc(matched, func(a, b listedServer) int { return compareCursor(a.cursor, b.cursor) })
	return matched[:min(len(matched), q.limit)], nil
}

func (s postgresTx) dueDomains(now time.Time) ([]row, error) {
	rows, err := s.tx.Query(s.ctx, `SELECT id, group_id, document FROM hostnames
		WHERE (document->>'dedicated') IS NULL AND ((document->>'verified') = 'false'
			OR COALESCE((document->>'check_after')::timestamptz, '-infinity'::timestamptz) <= $1)
		ORDER BY id`, now)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(r pgx.CollectableRow) (row, error) {
		var result row
		err := r.Scan(&result.id, &result.group, &result.data)
		return result, err
	})
}

func (s memoryTx) dueDomains(now time.Time) ([]row, error) {
	var result []row
	for _, r := range s.data[hostnames] {
		var domain hostnameRecord
		if err := json.Unmarshal(r.data, &domain); err != nil {
			return nil, err
		}
		if !domain.Dedicated && (!domain.Verified || !domain.CheckAfter.After(now)) {
			result = append(result, r)
		}
	}
	slices.SortFunc(result, func(a, b row) int { return cmp.Compare(a.id, b.id) })
	return result, nil
}
