-- +goose Up
CREATE TABLE moderation_punishments (
    id uuid PRIMARY KEY,
    player_uuid uuid NOT NULL,
    kind integer NOT NULL CHECK (kind BETWEEN 1 AND 6),
    server_id text NOT NULL,
    reason text NOT NULL,
    evidence text NOT NULL,
    issued_by text NOT NULL,
    issued_at timestamptz NOT NULL,
    expires_at timestamptz,
    revoked_at timestamptz,
    revoked_by text NOT NULL DEFAULT '',
    revoke_reason text NOT NULL DEFAULT '',
    ip_hash text CHECK (ip_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX moderation_punishments_player ON moderation_punishments (player_uuid, id DESC);
CREATE INDEX moderation_punishments_ip ON moderation_punishments (ip_hash) WHERE revoked_at IS NULL;

CREATE TABLE moderation_ip_observations (
    player_uuid uuid NOT NULL,
    ip_hash text NOT NULL CHECK (ip_hash ~ '^[0-9a-f]{64}$'),
    last_seen timestamptz NOT NULL,
    PRIMARY KEY (player_uuid, ip_hash)
);
CREATE INDEX moderation_ip_digest ON moderation_ip_observations (ip_hash, last_seen);
CREATE INDEX moderation_ip_age ON moderation_ip_observations (last_seen);

CREATE TABLE moderation_reports (
    id uuid PRIMARY KEY,
    reporter_uuid uuid NOT NULL,
    target_uuid uuid NOT NULL,
    category integer NOT NULL CHECK (category BETWEEN 1 AND 4),
    message text NOT NULL,
    server_id text NOT NULL,
    chat_context jsonb NOT NULL,
    state integer NOT NULL CHECK (state BETWEEN 1 AND 3),
    created_at timestamptz NOT NULL,
    claimed_by text NOT NULL DEFAULT '',
    claimed_at timestamptz,
    resolved_by text NOT NULL DEFAULT '',
    resolved_at timestamptz,
    resolution text NOT NULL DEFAULT ''
);
CREATE INDEX moderation_reports_state ON moderation_reports (state, id DESC);

CREATE TABLE moderation_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at timestamptz NOT NULL,
    principal text NOT NULL,
    actor text NOT NULL,
    action text NOT NULL,
    target text NOT NULL,
    result text NOT NULL
);

CREATE TABLE moderation_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    subject text NOT NULL,
    payload bytea NOT NULL
);

-- +goose Down
DROP TABLE moderation_outbox;
DROP TABLE moderation_audit;
DROP TABLE moderation_reports;
DROP TABLE moderation_ip_observations;
DROP TABLE moderation_punishments;
