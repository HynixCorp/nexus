-- +goose Up
CREATE TABLE progression_documents (
    kind text NOT NULL,
    player text NOT NULL,
    id text NOT NULL,
    data jsonb NOT NULL,
    PRIMARY KEY (kind, player, id)
);
CREATE INDEX progression_documents_player ON progression_documents (player, kind);

CREATE TABLE progression_scores (
    period integer NOT NULL,
    metric integer NOT NULL,
    bucket text NOT NULL,
    game text NOT NULL,
    key text NOT NULL,
    player text NOT NULL,
    value bigint NOT NULL,
    at timestamptz NOT NULL,
    PRIMARY KEY (period, metric, bucket, game, key, player)
);
CREATE INDEX progression_scores_leaders ON progression_scores
    (period, metric, bucket, game, key, value DESC, player);
CREATE INDEX progression_scores_player ON progression_scores (player);

CREATE TABLE progression_visibility (
    singleton boolean PRIMARY KEY CHECK (singleton),
    revision bigint NOT NULL
);
INSERT INTO progression_visibility VALUES (true, 0);

CREATE TABLE progression_outbox (
    id text PRIMARY KEY,
    subject text NOT NULL,
    payload bytea NOT NULL,
    next_attempt timestamptz NOT NULL
);
CREATE INDEX progression_outbox_due ON progression_outbox (next_attempt, id);

-- +goose Down
DROP TABLE progression_outbox;
DROP TABLE progression_visibility;
DROP TABLE progression_scores;
DROP TABLE progression_documents;
