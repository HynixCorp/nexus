package controlplane

import (
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"slices"
	"strings"
	"time"

	"github.com/HynixCorp/nexus/services/migrations"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/lock"
)

// Store supplies snapshot reads and atomic writes to control-plane metadata.
type Store interface {
	Read(context.Context, func(transaction) error) error
	Write(context.Context, func(transaction) error) error
	WriteMatches(context.Context, func(transaction) error) error
	Ping(context.Context) error
}

type table string

const (
	servers           table = "servers"
	serverMembers     table = "server_members"
	hostnames         table = "hostnames"
	templates         table = "templates"
	players           table = "players"
	plans             table = "plans"
	parties           table = "parties"
	partyMembers      table = "party_members"
	partyInvites      table = "party_invites"
	matchResults      table = "match_results"
	matchTickets      table = "matchmaking_tickets"
	matchPlayers      table = "matchmaking_players"
	matchReservations table = "matchmaking_reservations"
	playerStats       table = "player_stats"
	sessionReceipts   table = "session_receipts"
	wakeEvents        table = "wake_events"
	operations        table = "server_operations"
	outbox            table = "event_outbox"
	snapshotCleanups  table = "snapshot_cleanups"
)

type row struct {
	id, group string
	data      []byte
}

type transaction interface {
	lockMatches() error
	matchTicketCount() (int, error)
	nextMatchOrder() (int64, error)
	waitingBefore(queue string, order int64, now time.Time) (int32, error)
	insertMatchTicket(string, storedTicket) error
	removeMatchTicket(string) error
	get(table, string) (row, bool, error)
	scan(table, string) ([]row, error)
	put(table, row) error
	remove(table, string) error
	leaders(game, key string, limit int) ([]statScore, error)
	slugInUse(string) (bool, error)
	officialRealm(string) (serverRecord, error)
	pruneSessionReceipts(time.Time) error
	// listServers returns one ordered page of the catalog, filtered by the store.
	listServers(serverQuery) ([]listedServer, error)
	// dueDomains returns pending custom-domain claims and verified routes due for revalidation.
	dueDomains(now time.Time) ([]row, error)
}

func get[T any](tx transaction, name table, id string) (T, bool, error) {
	var value T
	r, found, err := tx.get(name, id)
	if !found || err != nil {
		return value, found, err
	}
	return value, true, json.Unmarshal(r.data, &value)
}

type record[T any] struct {
	id, group string
	value     T
}

func scan[T any](tx transaction, name table, group string) ([]record[T], error) {
	rows, err := tx.scan(name, group)
	if err != nil {
		return nil, err
	}
	result := make([]record[T], 0, len(rows))
	for _, r := range rows {
		item := record[T]{id: r.id, group: r.group}
		if err := json.Unmarshal(r.data, &item.value); err != nil {
			return nil, fmt.Errorf("decode %s %s: %w", name, r.id, err)
		}
		result = append(result, item)
	}
	return result, nil
}

func put(tx transaction, name table, id, group string, value any) error {
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return tx.put(name, row{id: id, group: group, data: data})
}

type postgresStore struct {
	pool *pgxpool.Pool
}

// NewPostgresStore applies pending migrations and uses the provided connection pool.
func NewPostgresStore(ctx context.Context, pool *pgxpool.Pool) (Store, error) {
	db := stdlib.OpenDBFromPool(pool)
	defer db.Close()
	locker, err := lock.NewPostgresSessionLocker()
	if err != nil {
		return nil, err
	}
	provider, err := goose.NewProvider(goose.DialectPostgres, db, migrations.Files, goose.WithSessionLocker(locker))
	if err != nil {
		return nil, err
	}
	if _, err := provider.Up(ctx); err != nil {
		return nil, fmt.Errorf("apply control-plane migrations: %w", err)
	}
	return &postgresStore{pool: pool}, nil
}

func (s *postgresStore) Ping(ctx context.Context) error { return s.pool.Ping(ctx) }

func (s *postgresStore) Read(ctx context.Context, run func(transaction) error) error {
	return s.transact(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly}, run)
}

const metadataWriteLock int64 = 5640006699610991

func (s *postgresStore) Write(ctx context.Context, run func(transaction) error) error {
	return s.transact(ctx, pgx.TxOptions{}, func(tx transaction) error {
		// Serialize metadata mutations that check more than one row (e.g. plan quotas).
		pg := tx.(postgresTx)
		if _, err := pg.tx.Exec(ctx, "SELECT pg_advisory_xact_lock($1)", metadataWriteLock); err != nil {
			return err
		}
		return run(tx)
	})
}

// WriteMatches serializes queue mutations across replicas without blocking unrelated metadata writes.
func (s *postgresStore) WriteMatches(ctx context.Context, run func(transaction) error) error {
	return s.transact(ctx, pgx.TxOptions{}, func(tx transaction) error {
		if err := tx.lockMatches(); err != nil {
			return err
		}
		return run(tx)
	})
}

func (s *postgresStore) transact(ctx context.Context, opts pgx.TxOptions, run func(transaction) error) error {
	tx, err := s.pool.BeginTx(ctx, opts)
	if err != nil {
		return err
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Second)
		defer cancel()
		_ = tx.Rollback(cleanup)
	}()
	if err := run(postgresTx{ctx: ctx, tx: tx}); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

type postgresTx struct {
	ctx context.Context
	tx  pgx.Tx
}

func (s postgresTx) lockMatches() error {
	var id int
	return s.tx.QueryRow(s.ctx, "SELECT id FROM matchmaking_lock WHERE id=1 FOR UPDATE").Scan(&id)
}

func (s postgresTx) get(name table, id string) (row, bool, error) {
	var r row
	err := s.tx.QueryRow(s.ctx, "SELECT id, group_id, document FROM "+string(name)+" WHERE id=$1", id).
		Scan(&r.id, &r.group, &r.data)
	if errors.Is(err, pgx.ErrNoRows) {
		return row{}, false, nil
	}
	return r, err == nil, err
}

func (s postgresTx) scan(name table, group string) ([]row, error) {
	query := "SELECT id, group_id, document FROM " + string(name)
	var args []any
	if group != "" {
		query += " WHERE group_id=$1"
		args = append(args, group)
	}
	query += " ORDER BY id"
	if name == outbox {
		query += " LIMIT 256"
	}
	rows, err := s.tx.Query(s.ctx, query, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(r pgx.CollectableRow) (row, error) {
		var result row
		err := r.Scan(&result.id, &result.group, &result.data)
		return result, err
	})
}

func (s postgresTx) put(name table, r row) error {
	_, err := s.tx.Exec(s.ctx, "INSERT INTO "+string(name)+
		" (id, group_id, document) VALUES ($1, $2, $3) ON CONFLICT (id) DO UPDATE"+
		" SET group_id=EXCLUDED.group_id, document=EXCLUDED.document", r.id, r.group, r.data)
	return err
}

func (s postgresTx) remove(name table, id string) error {
	_, err := s.tx.Exec(s.ctx, "DELETE FROM "+string(name)+" WHERE id=$1", id)
	return err
}

type memoryStore struct {
	lock    chan struct{}
	data    map[table]map[string]row
	matches memoryMatchRows
}

// NewMemoryStore creates an empty, process-local store with the default plans.
func NewMemoryStore() Store {
	s := &memoryStore{lock: make(chan struct{}, 1), data: make(map[table]map[string]row),
		matches: memoryMatchRows{byID: make(map[table]map[string]row), byGroup: make(map[table]map[string]map[string]row)}}
	s.lock <- struct{}{}
	tx := memoryTx{data: s.data}
	for id, plan := range defaultPlans {
		if err := put(tx, plans, id, "", plan); err != nil {
			panic(err)
		}
	}
	return s
}

func (s *memoryStore) Ping(ctx context.Context) error { return ctx.Err() }

func (s *memoryStore) Read(ctx context.Context, run func(transaction) error) error {
	return s.transact(ctx, false, run)
}

func (s *memoryStore) Write(ctx context.Context, run func(transaction) error) error {
	return s.transact(ctx, true, run)
}

func (s *memoryStore) WriteMatches(ctx context.Context, run func(transaction) error) error {
	return s.Write(ctx, run)
}

func (s *memoryStore) transact(ctx context.Context, write bool, run func(transaction) error) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-s.lock:
	}
	data := s.data
	defer func() { s.lock <- struct{}{} }()
	if !write {
		return run(memoryTx{data: data, matches: &s.matches, readOnly: true})
	}
	data = maps.Clone(data)
	tx := memoryTx{data: data, copied: make(map[table]bool), matches: &s.matches, matchChanges: make(map[table]map[string]row)}
	if err := run(tx); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	s.data = data
	s.matches.apply(tx.matchChanges)
	return nil
}

type memoryTx struct {
	data         map[table]map[string]row
	copied       map[table]bool
	readOnly     bool
	matches      *memoryMatchRows
	matchChanges map[table]map[string]row
}

func (s memoryTx) lockMatches() error { return nil }

func (s memoryTx) get(name table, id string) (row, bool, error) {
	if matchTable(name) {
		r, found := s.getMatchRow(name, id)
		return r, found, nil
	}
	r, found := s.data[name][id]
	return r, found, nil
}

func (s memoryTx) scan(name table, group string) ([]row, error) {
	if matchTable(name) {
		return s.scanMatchRows(name, group), nil
	}
	var result []row
	for _, r := range s.data[name] {
		if group != "" && r.group != group {
			continue
		}
		result = append(result, r)
	}
	slices.SortFunc(result, func(a, b row) int { return cmp.Compare(a.id, b.id) })
	if name == outbox {
		result = result[:min(256, len(result))]
	}
	return result, nil
}

func (s memoryTx) writable(name table) map[string]row {
	current := s.data[name]
	switch {
	case current == nil:
		current = make(map[string]row)
	case s.copied != nil && !s.copied[name]:
		current = maps.Clone(current)
	}
	s.data[name] = current
	if s.copied != nil {
		s.copied[name] = true
	}
	return current
}

func (s memoryTx) put(name table, r row) error {
	if s.readOnly {
		return errors.New("read-only transaction")
	}
	if matchTable(name) {
		s.stageMatchRow(name, r)
		return nil
	}
	s.writable(name)[r.id] = r
	return nil
}

func (s memoryTx) remove(name table, id string) error {
	if s.readOnly {
		return errors.New("read-only transaction")
	}
	if matchTable(name) {
		s.stageMatchRow(name, row{id: id})
		return nil
	}
	delete(s.writable(name), id)
	return nil
}

type statScore struct {
	player string
	value  int64
}

func (s postgresTx) leaders(game, key string, limit int) ([]statScore, error) {
	rows, err := s.tx.Query(s.ctx, `SELECT substring(id from length(group_id)+2), (document ->> $2)::bigint
		FROM player_stats WHERE group_id=$1 AND jsonb_exists(document, $2)
		ORDER BY 2 DESC, id COLLATE "C" LIMIT $3`, game, key, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (statScore, error) {
		var entry statScore
		err := row.Scan(&entry.player, &entry.value)
		return entry, err
	})
}

func (s memoryTx) leaders(game, key string, limit int) ([]statScore, error) {
	rows, err := scan[map[string]int64](s, playerStats, game)
	if err != nil {
		return nil, err
	}
	entries := make([]statScore, 0, len(rows))
	for _, item := range rows {
		if value, exists := item.value[key]; exists {
			entries = append(entries, statScore{player: strings.TrimPrefix(item.id, game+":"), value: value})
		}
	}
	slices.SortFunc(entries, func(a, b statScore) int {
		return cmp.Or(cmp.Compare(b.value, a.value), cmp.Compare(a.player, b.player))
	})
	return entries[:min(limit, len(entries))], nil
}

func (s postgresTx) slugInUse(slug string) (bool, error) {
	var exists bool
	err := s.tx.QueryRow(s.ctx, `SELECT EXISTS (
		SELECT 1 FROM servers WHERE document->'server'->>'slug' = $1 AND document->'server'->>'slug' <> ''
	)`, slug).Scan(&exists)
	return exists, err
}

func (s memoryTx) slugInUse(slug string) (bool, error) {
	all, err := scan[serverRecord](s, servers, "")
	if err != nil {
		return false, err
	}
	return slices.ContainsFunc(all, func(r record[serverRecord]) bool { return r.value.Server.Slug == slug }), nil
}
