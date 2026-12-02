package controlplane

import (
	"encoding/json"
	"fmt"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/jackc/pgx/v5"
)

// scanGrouped fetches related rows for a page or fleet in a single PostgreSQL
// round trip. Within a group, rows retain the same ID order as scan.
func scanGrouped[T any](tx transaction, name table, groups []string) (map[string][]record[T], error) {
	result := make(map[string][]record[T], len(groups))
	if len(groups) == 0 {
		return result, nil
	}
	if pg, ok := tx.(postgresTx); ok {
		rows, err := pg.tx.Query(pg.ctx, "SELECT id, group_id, document FROM "+string(name)+
			" WHERE group_id = ANY($1) ORDER BY id", groups)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		for rows.Next() {
			var item record[T]
			var raw []byte
			if err := rows.Scan(&item.id, &item.group, &raw); err != nil {
				return nil, err
			}
			if err := json.Unmarshal(raw, &item.value); err != nil {
				return nil, fmt.Errorf("decode %s %s: %w", name, item.id, err)
			}
			result[item.group] = append(result[item.group], item)
		}
		return result, rows.Err()
	}
	for _, group := range groups {
		items, err := scan[T](tx, name, group)
		if err != nil {
			return nil, err
		}
		result[group] = items
	}
	return result, nil
}

func hydrateDirectoryPage(tx transaction, page []listedServer) ([]*v1.Server, error) {
	ids := make([]string, 0, len(page))
	for _, item := range page {
		ids = append(ids, item.record.Server.Id)
	}
	members, err := scanGrouped[string](tx, serverMembers, ids)
	if err != nil {
		return nil, err
	}
	domains, err := scanGrouped[hostnameRecord](tx, hostnames, ids)
	if err != nil {
		return nil, err
	}
	servers := make([]*v1.Server, 0, len(page))
	for _, item := range page {
		id := item.record.Server.Id
		servers = append(servers, projectServerRelations(item.record, members[id], domains[id]))
	}
	return servers, nil
}

func matchReadyAddresses(tx transaction, ids []string) (map[string]*v1.Address, error) {
	addresses := make(map[string]*v1.Address, len(ids))
	if pg, ok := tx.(postgresTx); ok {
		const query = `SELECT id, document->'server'->'address' FROM servers WHERE id = ANY($1)
			AND COALESCE((document->'server'->>'phase')::int, 0) = $2
			AND document->>'deleting' IS NULL AND document->'server'->'address' IS NOT NULL`
		rows, err := pg.tx.Query(pg.ctx, query, ids, int32(v1.ServerPhase_SERVER_PHASE_READY))
		if err != nil {
			return nil, err
		}
		var id string
		var raw []byte
		_, err = pgx.ForEachRow(rows, []any{&id, &raw}, func() error {
			var address *v1.Address
			if err := json.Unmarshal(raw, &address); err != nil {
				return fmt.Errorf("decode server %s address: %w", id, err)
			}
			addresses[id] = address
			return nil
		})
		return addresses, err
	}
	for _, id := range ids {
		item, found, err := get[serverRecord](tx, servers, id)
		if err != nil {
			return nil, err
		}
		if found && !item.Deleting && item.Server.Phase == v1.ServerPhase_SERVER_PHASE_READY && item.Server.Address != nil {
			addresses[id] = item.Server.Address
		}
	}
	return addresses, nil
}

// waitingPlayerIDs uses the existing ticket-to-player index. Supporter priority needs the
// roster UUIDs only, so this avoids transmitting and decoding ticket payloads
// on each enqueue and matchmaking tick.
func waitingPlayerIDs(tx transaction, group string, extra []*v1.PlayerRef, now time.Time) (map[string]bool, error) {
	if pg, ok := tx.(postgresTx); ok {
		query := `SELECT p.id FROM matchmaking_players p JOIN matchmaking_tickets t ON p.group_id = t.id
			WHERE t.document->>'Assignment' IS NULL AND (t.document->>'Expires')::timestamptz > $1`
		args := []any{now}
		if group != "" {
			query += " AND t.group_id = $2"
			args = append(args, group)
		}
		rows, err := pg.tx.Query(pg.ctx, query, args...)
		if err != nil {
			return nil, err
		}
		ids := queuePlayers(nil, extra, now)
		var id string
		_, err = pgx.ForEachRow(rows, []any{&id}, func() error {
			ids[id] = true
			return nil
		})
		return ids, err
	}
	tickets, err := scan[storedTicket](tx, matchTickets, group)
	if err != nil {
		return nil, err
	}
	return queuePlayers(tickets, extra, now), nil
}
