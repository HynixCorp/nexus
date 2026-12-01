// Package moderation implements Nexus enforcement, staff audit and reports.
package moderation

import (
	"context"
	"errors"
	"time"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

// ErrNotFound means an entity does not exist and ErrConflict means its current state disallows a change.
var (
	ErrNotFound = errors.New("moderation record not found")
	ErrConflict = errors.New("moderation record state conflict")
)

// Page selects a bounded descending page by UUIDv7.
type Page struct {
	Before string
	Limit  int
}

// Selection identifies punishments by ID or by player, family and scope.
type Selection struct {
	ID, Player, Server string
	Kind               v1.PunishmentKind
}

// Audit records the signed service principal, delegated staff identity and result.
type Audit struct {
	Principal, Actor, Action, Target, Result string
	At                                       time.Time
}

// Event is a binary protobuf message queued for NATS in the mutation transaction.
type Event struct {
	Subject string
	Data    []byte
}

// Transaction contains the writes that may be committed together with an audit entry and event.
type Transaction interface {
	InsertPunishment(context.Context, *v1.Punishment, string) error
	Revoke(context.Context, Selection, string, string, time.Time) ([]*v1.Punishment, error)
	InsertReport(context.Context, *v1.Report) error
	ChangeReport(context.Context, string, v1.ReportState, string, string, bool, time.Time) (*v1.Report, error)
	AppendAudit(context.Context, Audit) error
	Enqueue(context.Context, Event) error
}

// Store isolates durable moderation data and transactional event delivery.
type Store interface {
	Transact(context.Context, func(Transaction) error) error
	ObserveIP(context.Context, string, string, time.Time) error
	PruneIP(context.Context, time.Time) error
	Active(context.Context, string, string, string, time.Time) ([]*v1.Punishment, error)
	History(context.Context, string, Page) ([]*v1.Punishment, error)
	Alts(context.Context, string, time.Time, int) ([]string, error)
	Reports(context.Context, string, v1.ReportState, Page) ([]*v1.Report, error)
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
