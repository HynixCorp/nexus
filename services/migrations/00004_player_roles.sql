-- +goose Up
-- Players holding at least one network role, so the staff list never scans
-- every profile. The profile's "roles" stay authoritative; the document here
-- records when and by whom they were last changed.
CREATE TABLE player_roles (
    id text PRIMARY KEY REFERENCES players(id) ON DELETE CASCADE,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

INSERT INTO player_roles (id, document)
SELECT id, '{}'::jsonb FROM players
WHERE CASE WHEN jsonb_typeof(document->'roles') = 'array'
    THEN jsonb_array_length(document->'roles') > 0 ELSE false END;

-- Append-only audit log of applied role changes. group_id is the target player.
CREATE TABLE player_role_changes (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX player_role_changes_player ON player_role_changes (group_id);

-- +goose Down
DROP TABLE player_role_changes;
DROP TABLE player_roles;
