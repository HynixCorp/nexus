-- +goose Up
CREATE TABLE social_records (
    kind text NOT NULL,
    owner text NOT NULL,
    id text NOT NULL,
    document jsonb NOT NULL,
    expires_at timestamptz,
    PRIMARY KEY (kind, owner, id)
);
CREATE INDEX social_records_expiry ON social_records (expires_at) WHERE expires_at IS NOT NULL;

CREATE INDEX social_guild_ranking ON social_records
    ((COALESCE((document->>'xp')::bigint, 0)) DESC, id) WHERE kind = 'guild';

CREATE TABLE social_outbox (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event bytea NOT NULL,
    expires_at timestamptz NOT NULL
);

CREATE TABLE social_match_results (
    id text PRIMARY KEY,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
-- +goose Down
DROP TABLE social_match_results, social_outbox, social_records;
