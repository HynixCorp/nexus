-- +goose Up
-- Durable progress of storage purges for explicitly deleted worlds.
-- group_id is 'pending' until every object version is confirmed gone, then 'done'.
CREATE TABLE snapshot_cleanups (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX snapshot_cleanups_state ON snapshot_cleanups (group_id);

-- Custom domains checked by the verification worker: unverified claims and
-- verified routes due for revalidation.
DROP INDEX hostnames_pending;
CREATE INDEX hostnames_custom ON hostnames (id) WHERE (document->>'dedicated') IS NULL;

-- Default order of the public server directory.
CREATE INDEX servers_directory ON servers (
    (COALESCE((document->'server'->>'online_players')::int, 0)) DESC, (id COLLATE "C")
) WHERE (document->>'deleting') IS NULL AND COALESCE((document->'server'->>'visibility')::int, 0) = 1;

-- +goose Down
DROP INDEX servers_directory;
DROP INDEX hostnames_custom;
CREATE INDEX hostnames_pending ON hostnames (id) WHERE (document->>'verified') = 'false';
DROP TABLE snapshot_cleanups;
