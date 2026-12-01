-- +goose Up
CREATE TABLE matchmaking_lock (id integer PRIMARY KEY CHECK (id = 1));
INSERT INTO matchmaking_lock (id) VALUES (1);

CREATE TABLE matchmaking_tickets (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);

CREATE TABLE matchmaking_reservations (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);

-- +goose Down
DROP TABLE matchmaking_reservations;
DROP TABLE matchmaking_tickets;
DROP TABLE matchmaking_lock;
