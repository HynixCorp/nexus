package moderation

import (
	"context"
	"maps"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type storedPunishment struct {
	issuer rank
	record *v1.Punishment
	hash   string
}

type observation struct {
	player, hash string
}

type memoryData struct {
	punishments map[string]storedPunishment
	reports     map[string]*v1.Report
	audit       []Audit
	events      []Event
}

// MemoryStore holds ephemeral moderation data for local development and tests.
type MemoryStore struct {
	mu       sync.Mutex
	delivery sync.Mutex
	memoryData
	observations map[observation]time.Time
}

// NewMemoryStore creates an empty moderation store.
func NewMemoryStore() *MemoryStore {
	return &MemoryStore{
		memoryData:   memoryData{punishments: make(map[string]storedPunishment), reports: make(map[string]*v1.Report)},
		observations: make(map[observation]time.Time),
	}
}

func (s *MemoryStore) Transact(ctx context.Context, apply func(Transaction) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	next := s.memoryData
	next.punishments = maps.Clone(next.punishments)
	next.reports = maps.Clone(next.reports)
	if err := apply(&next); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	s.memoryData = next
	return nil
}

func (s *memoryData) InsertPunishment(_ context.Context, p *v1.Punishment, hash string, issuer rank) error {
	s.punishments[p.Id] = storedPunishment{record: proto.CloneOf(p), hash: hash, issuer: issuer}
	return nil
}

func (s *memoryData) Revoke(_ context.Context, sel Selection, actor, reason string, now time.Time, actorRank rank) ([]*v1.Punishment, error) {
	var changes []*v1.Punishment
	for _, record := range s.punishments {
		p := record.record
		if sel.ID != "" && sel.ID != p.Id || sel.ID == "" &&
			(p.PlayerUuid != sel.Player || p.ServerId != sel.Server ||
				ban(sel.Kind) != ban(p.Kind) || mute(sel.Kind) != mute(p.Kind)) {
			continue
		}
		if !active(p, now) {
			continue
		}
		if actorRank < record.issuer {
			return nil, higherIssuer()
		}
		p = proto.CloneOf(p)
		p.RevokedAt, p.RevokedBy, p.RevokeReason = timestamppb.New(now), actor, reason
		s.punishments[p.Id] = storedPunishment{record: p, hash: record.hash, issuer: record.issuer}
		changes = append(changes, proto.CloneOf(p))
	}
	if len(changes) == 0 {
		return nil, ErrNotFound
	}
	sortPunishments(changes)
	return changes, nil
}

func (s *memoryData) InsertReport(_ context.Context, report *v1.Report, policy ReportPolicy) error {
	now, recent := report.CreatedAt.AsTime(), 0
	for _, earlier := range s.reports {
		if earlier.ReporterUuid != report.ReporterUuid {
			continue
		}
		age := now.Sub(earlier.CreatedAt.AsTime())
		if policy.deduplicated() && age < policy.DuplicateWindow && earlier.TargetUuid == report.TargetUuid &&
			earlier.ServerId == report.ServerId && earlier.Category == report.Category {
			return ErrReportDuplicate
		}
		if age < policy.Window {
			recent++
		}
	}
	if policy.limited() && recent >= policy.Limit {
		return ErrReportLimited
	}
	s.reports[report.Id] = proto.CloneOf(report)
	return nil
}

func (s *memoryData) ChangeReport(_ context.Context, id string, state v1.ReportState, actor, resolution string, admin bool, now time.Time) (*v1.Report, error) {
	report, ok := s.reports[id]
	if !ok {
		return nil, ErrNotFound
	}
	report = proto.CloneOf(report)
	switch state {
	case v1.ReportState_REPORT_STATE_CLAIMED:
		if report.State != v1.ReportState_REPORT_STATE_OPEN {
			return nil, ErrConflict
		}
		report.ClaimedBy, report.ClaimedAt = actor, timestamppb.New(now)
	case v1.ReportState_REPORT_STATE_RESOLVED:
		if report.State == v1.ReportState_REPORT_STATE_RESOLVED || !admin && report.ClaimedBy != actor {
			return nil, ErrConflict
		}
		report.ResolvedBy, report.ResolvedAt, report.Resolution = actor, timestamppb.New(now), resolution
	default:
		return nil, ErrConflict
	}
	report.State = state
	s.reports[id] = report
	return proto.CloneOf(report), nil
}

func (s *memoryData) AppendAudit(_ context.Context, entry Audit) error {
	s.audit = append(s.audit, entry)
	return nil
}

func (s *memoryData) Enqueue(_ context.Context, event Event) error {
	s.events = append(s.events, event)
	return nil
}

func (s *MemoryStore) ObserveIP(_ context.Context, player, hash string, now time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	key := observation{player, hash}
	if now.After(s.observations[key]) {
		s.observations[key] = now
	}
	return nil
}

func (s *MemoryStore) PruneIP(_ context.Context, before time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	maps.DeleteFunc(s.observations, func(_ observation, at time.Time) bool { return at.Before(before) })
	return nil
}

func (s *MemoryStore) Active(_ context.Context, player, hash, server string, now time.Time) ([]activePunishment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var found []activePunishment
	for _, record := range s.punishments {
		p := record.record
		if (p.PlayerUuid == player || hash != "" && record.hash == hash) &&
			(server == "" || p.ServerId == "" || p.ServerId == server) && active(p, now) {
			found = append(found, activePunishment{proto.CloneOf(p), record.issuer})
		}
	}
	slices.SortFunc(found, func(a, b activePunishment) int { return strings.Compare(b.Id, a.Id) })
	return found, nil
}

func (s *MemoryStore) History(_ context.Context, player string, page Page) ([]*v1.Punishment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var found []*v1.Punishment
	for _, record := range s.punishments {
		p := record.record
		if p.PlayerUuid == player && (page.Before == "" || p.Id < page.Before) {
			copy := proto.CloneOf(p)
			copy.IssuerRank = int32(record.issuer)
			found = append(found, copy)
		}
	}
	sortPunishments(found)
	return found[:min(page.Limit, len(found))], nil
}

func sortPunishments(found []*v1.Punishment) {
	slices.SortFunc(found, func(a, b *v1.Punishment) int { return strings.Compare(b.Id, a.Id) })
}

func (s *MemoryStore) Alts(_ context.Context, player string, since time.Time, limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	hashes := make(map[string]bool)
	players := make(map[string]bool)
	for observation, at := range s.observations {
		if observation.player == player && !at.Before(since) {
			hashes[observation.hash] = true
		}
	}
	for observation, at := range s.observations {
		if observation.player != player && hashes[observation.hash] && !at.Before(since) {
			players[observation.player] = true
		}
	}
	found := slices.Sorted(maps.Keys(players))
	return found[:min(limit, len(found))], nil
}

func (s *MemoryStore) Reports(_ context.Context, f ReportFilter, page Page) ([]*v1.Report, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var found []*v1.Report
	for _, r := range s.reports {
		if (f.ID == "" || r.Id == f.ID) && (f.Target == "" || r.TargetUuid == f.Target) &&
			(f.Server == "" || r.ServerId == f.Server) && (f.State == 0 || r.State == f.State) &&
			(!f.GuardOnly || strings.HasPrefix(r.Message, guardTag)) && (page.Before == "" || r.Id < page.Before) {
			found = append(found, proto.CloneOf(r))
		}
	}
	sort.Slice(found, func(i, j int) bool { return found[i].Id > found[j].Id })
	return found[:min(page.Limit, len(found))], nil
}

func (s *MemoryStore) Deliver(ctx context.Context, send func(Event) error) (bool, error) {
	s.delivery.Lock()
	defer s.delivery.Unlock()
	s.mu.Lock()
	if len(s.events) == 0 {
		s.mu.Unlock()
		return false, nil
	}
	event := s.events[0]
	s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return false, err
	}
	if err := send(event); err != nil {
		return false, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.events[0] = Event{}
	s.events = s.events[1:]
	return true, nil
}
