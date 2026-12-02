package progression

import (
	"context"
	"encoding/json"
	"time"
)

// Store hosts atomic progression writes and consistent read snapshots.
type Store interface {
	read(context.Context, func(transaction) error) error
	write(context.Context, func(transaction) error) error
	pending(context.Context, time.Time, int) ([]delivery, error)
	finish(context.Context, string, time.Time) error
}

type documentKey struct {
	Kind, Player, ID string
}

type document struct {
	ID   string
	Data json.RawMessage
}

type scoreAggregation string

const (
	scoreSum    scoreAggregation = ""
	scoreLatest scoreAggregation = "latest"
	scoreBest   scoreAggregation = "best"
)

type scoreChange struct {
	Board       board
	Player      string
	Value       int64
	At          time.Time
	Aggregation scoreAggregation
}

type delivery struct {
	ID      string
	Subject string
	Payload []byte
}

type transaction interface {
	get(documentKey) (json.RawMessage, error)
	put(documentKey, json.RawMessage) error
	list(kind, player string) ([]document, error)
	keys(kind string, after documentKey, limit int) ([]documentKey, error)
	getPlayers(kind, id string, players []string) (map[string]rank, error)
	pruneSessions(before time.Time) error
	reset(player string) error
	insertOutcome(player, game, mode string, outcome streakOutcome) (bool, error)
	streakHistory(player, game, mode string, from, until time.Time) ([]streakOutcome, error)
	changeScores([]scoreChange) error
	deleteScore(board, string) (bool, error)
	hasScores(board) (bool, error)
	top(board, int) ([]score, error)
	myRank(board, string) (*score, error)
	visibilityRevision() (int64, error)
	changeVisibility() error
	enqueue(delivery, time.Time) error
}

func load[T any](tx transaction, kind, player, id string) (T, bool, error) {
	var value T
	raw, err := tx.get(documentKey{kind, player, id})
	if err != nil || raw == nil {
		return value, false, err
	}
	return value, true, json.Unmarshal(raw, &value)
}

func save[T any](tx transaction, kind, player, id string, data T) error {
	raw, err := json.Marshal(data)
	if err != nil {
		return err
	}
	return tx.put(documentKey{kind, player, id}, raw)
}

func loadAll[T any](tx transaction, kind, player string) ([]T, error) {
	rows, err := tx.list(kind, player)
	if err != nil {
		return nil, err
	}
	values := make([]T, len(rows))
	for index, row := range rows {
		if err := json.Unmarshal(row.Data, &values[index]); err != nil {
			return nil, err
		}
	}
	return values, nil
}
