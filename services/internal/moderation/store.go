// Package moderation implements Nexus enforcement, staff audit and reports.
package moderation

import (
	"context"
	"errors"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

// ErrNotFound means an entity does not exist and ErrConflict means its current state disallows a change.
var (
	ErrNotFound = errors.New("moderation record not found")
	ErrConflict = errors.New("moderation record state conflict")
)

// ErrReportLimited means the reporter reached ReportPolicy.Limit and ErrReportDuplicate
// means the same report was already filed within ReportPolicy.DuplicateWindow.
var (
	ErrReportLimited   = errors.New("moderation report rate limit reached")
	ErrReportDuplicate = errors.New("moderation report already filed")
)

// ReportPolicy bounds how often one player can file reports. Stores enforce it in the
// transaction that inserts the report, so concurrent submissions cannot exceed it.
type ReportPolicy struct {
	// Limit is the number of reports one reporter may file within Window. Zero disables it.
	Limit  int
	Window time.Duration
	// DuplicateWindow rejects another report with the same reporter, target, server
	// and category. Zero disables it.
	DuplicateWindow time.Duration
}

// DefaultReportPolicy allows five reports per reporter in ten minutes and one report
// per target, server and category in thirty minutes.
var DefaultReportPolicy = ReportPolicy{Limit: 5, Window: 10 * time.Minute, DuplicateWindow: 30 * time.Minute}

func (p ReportPolicy) limited() bool      { return p.Limit > 0 && p.Window > 0 }
func (p ReportPolicy) deduplicated() bool { return p.DuplicateWindow > 0 }

// Page selects a bounded descending page by UUIDv7.
type Page struct {
	Before string
	Limit  int
}

// ReportFilter selects reports by optional identity, state, and evidence source.
type ReportFilter struct {
	ID, Target, Server string
	State              v1.ReportState
	GuardOnly          bool
}

// Selection identifies punishments by ID or by player, family and scope.
type Selection struct {
	ID, Player, Server string
	Kind               v1.PunishmentKind
}

// Audit records the signed service principal, delegated staff identity and result.
type Audit struct {
	Principal, Actor, Action, Target, Result, Detail string
	At                                               time.Time
}

// Event is a binary protobuf message queued for NATS in the mutation transaction.
type Event struct {
	Subject string
	Data    []byte
}

// Transaction contains the writes that may be committed together with an audit entry and event.
type Transaction interface {
	// InsertPunishment stores a punishment with its optional IP digest and issuer rank.
	InsertPunishment(context.Context, *v1.Punishment, string, rank) error
	// Revoke lifts the selected active punishments, or none of them when the actor's
	// rank is below the rank that issued any one of them.
	Revoke(context.Context, Selection, string, string, time.Time, rank) ([]*v1.Punishment, error)
	// InsertReport stores a report unless the policy rejects it with ErrReportLimited
	// or ErrReportDuplicate, measured from the report's creation time.
	InsertReport(context.Context, *v1.Report, ReportPolicy) error
	ChangeReport(context.Context, string, v1.ReportState, string, string, bool, time.Time) (*v1.Report, error)
	// Extend updates an active temporary punishment without changing its identity.
	Extend(context.Context, string, time.Time, time.Time, rank, bool) (*v1.Punishment, bool, error)
	// AddReportNote appends to a report claimed by the actor, or any unresolved report for admins.
	AddReportNote(context.Context, string, *v1.ReportNote, bool) (*v1.Report, error)
	AppendAudit(context.Context, Audit) error
	Enqueue(context.Context, Event) error
}

// activePunishment retains the authority needed to evaluate a shared-IP match.
type activePunishment struct {
	*v1.Punishment
	issuer rank
}

// Store isolates durable moderation data and transactional event delivery.
type Store interface {
	Transact(context.Context, func(Transaction) error) error
	ObserveIP(context.Context, string, string, time.Time) error
	PruneIP(context.Context, time.Time) error
	Active(context.Context, string, string, string, time.Time) ([]activePunishment, error)
	PunishmentPlayer(context.Context, string) (string, error)
	History(context.Context, string, Page) ([]*v1.Punishment, error)
	Alts(context.Context, string, time.Time, int) ([]string, error)
	Reports(context.Context, ReportFilter, Page) ([]*v1.Report, error)
	StaffAudit(context.Context, *v1.ListStaffAuditRequest) ([]*v1.StaffAuditEntry, error)
	// Deliver acknowledges one queued event only after send succeeds.
	Deliver(context.Context, func(Event) error) (bool, error)
}

func ban(kind v1.PunishmentKind) bool {
	return kind == v1.PunishmentKind_PUNISHMENT_KIND_BAN || kind == v1.PunishmentKind_PUNISHMENT_KIND_TEMPBAN
}

func mute(kind v1.PunishmentKind) bool {
	return kind == v1.PunishmentKind_PUNISHMENT_KIND_MUTE || kind == v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE
}

func active(p *v1.Punishment, now time.Time) bool {
	return (ban(p.Kind) || mute(p.Kind)) && p.RevokedAt == nil &&
		(p.ExpiresAt == nil || p.ExpiresAt.AsTime().After(now))
}
