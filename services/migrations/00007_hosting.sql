-- +goose Up
CREATE TABLE hosting_state (
    id text PRIMARY KEY REFERENCES servers(id) ON DELETE CASCADE,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX hosting_state_work ON hosting_state (group_id) WHERE group_id <> '';

CREATE TABLE hosting_console_audit (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX hosting_console_audit_server ON hosting_console_audit (group_id);

-- +goose Down
DROP TABLE hosting_console_audit;
DROP TABLE hosting_state;
