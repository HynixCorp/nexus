// Package growth implements player acquisition, retention and analytics.
package growth

import (
	"context"
	"encoding/json"
	"errors"
	"time"
)

type job struct {
	ID, Kind, Player string
	Payload          json.RawMessage
	Attempts         int
	Due              time.Time
}

type event struct {
	ID, Kind, Player, Game, Product, Currency string
	At                                        time.Time
	Gross, Refund, Seconds, Purchases         int64
}

type transaction interface {
	get(key string, value any) (bool, error)
	put(key string, value any) error
	remove(key string) error
	enqueue(job) error
	pending(id string) (bool, error)
	record(event) error
	recordOnce(event) (bool, error)
}

// Store provides atomic growth state changes and durable delivery.
type Store interface {
	update(context.Context, string, func(transaction) error) error
	keys(ctx context.Context, prefix, after string, limit int) ([]string, error)
	take(context.Context, time.Time) (*job, error)
	finish(context.Context, job, time.Time) error
	report(context.Context, time.Time, time.Time, time.Time) (*report, error)
	purge(context.Context, time.Time, time.Time) error
	erase(context.Context, string, func(transaction, string) error) error
}

func read[T any](tx transaction, key string) (T, error) {
	var value T
	_, err := tx.get(key, &value)
	return value, err
}

func enqueue(tx transaction, kind, id, player string, payload any, at time.Time) error {
	body, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	return tx.enqueue(job{ID: id, Kind: kind, Player: player, Payload: body, Due: at})
}

var (
	errInvalid    = errors.New("invalid request")
	errConflict   = errors.New("growth record conflicts with existing state")
	errIneligible = errors.New("player is not eligible")
	errDisabled   = errors.New("growth feature is disabled")
	errRate       = errors.New("growth limit reached")
)

const dateFormat = "2006-01-02"

func day(t time.Time) time.Time { return t.UTC().Truncate(24 * time.Hour) }
func date(t time.Time) string   { return day(t).Format(dateFormat) }
