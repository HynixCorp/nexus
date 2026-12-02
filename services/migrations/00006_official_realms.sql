-- +goose Up
CREATE UNIQUE INDEX servers_official_key ON servers ((document->>'official_key'))
    WHERE document->>'official_key' IS NOT NULL;

CREATE TABLE session_receipts (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX session_receipts_window ON session_receipts (group_id);

-- +goose Down
DROP TABLE session_receipts;
DROP INDEX servers_official_key;
