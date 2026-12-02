-- +goose Up
CREATE TABLE growth_state (
    key text COLLATE "C" PRIMARY KEY,
    value jsonb NOT NULL
);

CREATE TABLE growth_outbox (
    id text PRIMARY KEY,
    kind text NOT NULL,
    player text NOT NULL,
    payload jsonb NOT NULL,
    due timestamptz NOT NULL,
    attempts integer NOT NULL DEFAULT 0
);
CREATE INDEX growth_outbox_due ON growth_outbox(due, id);

CREATE TABLE growth_event_ids (
    id text PRIMARY KEY
);
CREATE TABLE growth_first_activity (
    player uuid PRIMARY KEY,
    day date NOT NULL
);
CREATE INDEX growth_first_activity_day ON growth_first_activity(day, player);
CREATE TABLE growth_activity (
    day date NOT NULL,
    player uuid NOT NULL,
    active boolean NOT NULL DEFAULT false,
    joined boolean NOT NULL DEFAULT false,
    checkout boolean NOT NULL DEFAULT false,
    paid boolean NOT NULL DEFAULT false,
    votes bigint NOT NULL DEFAULT 0,
    referrals bigint NOT NULL DEFAULT 0,
    session_starts bigint NOT NULL DEFAULT 0,
    session_ends bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(day, player)
);
CREATE TABLE growth_revenue (
    day date NOT NULL,
    product text NOT NULL,
    currency text NOT NULL,
    gross bigint NOT NULL DEFAULT 0,
    refunds bigint NOT NULL DEFAULT 0,
    purchases bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(day, product, currency)
);
CREATE TABLE growth_playtime (
    day date NOT NULL,
    game text NOT NULL,
    seconds bigint NOT NULL,
    PRIMARY KEY(day, game)
);

-- +goose Down
DROP TABLE growth_playtime, growth_revenue, growth_activity, growth_first_activity, growth_event_ids, growth_outbox, growth_state;
