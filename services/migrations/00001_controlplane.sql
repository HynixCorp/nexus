-- +goose Up
CREATE TABLE plans (
    id text PRIMARY KEY,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

INSERT INTO plans (id, document) VALUES
    ('free', '{"rank":0,"max_owned":1,"max_memory_mb":2048,"persistent":true,"custom_domains":0}'),
    ('plus', '{"rank":1,"max_owned":3,"max_memory_mb":4096,"persistent":true,"custom_domains":3}'),
    ('pro',  '{"rank":2,"max_owned":10,"max_memory_mb":8192,"persistent":true,"custom_domains":10}');

CREATE TABLE servers (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX servers_owner ON servers (group_id);
CREATE UNIQUE INDEX servers_slug ON servers ((document->'server'->>'slug'))
    WHERE document->'server'->>'slug' <> '';

CREATE TABLE server_members (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    document jsonb NOT NULL
);
CREATE INDEX server_members_server ON server_members (group_id);

CREATE TABLE hostnames (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    document jsonb NOT NULL
);
CREATE INDEX hostnames_server ON hostnames (group_id);
CREATE INDEX hostnames_pending ON hostnames (id) WHERE (document->>'verified') = 'false';

CREATE TABLE templates (
    id text PRIMARY KEY,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

CREATE TABLE players (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES plans(id),
    document jsonb NOT NULL
);

CREATE TABLE parties (
    id text PRIMARY KEY,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

CREATE TABLE party_members (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES parties(id) ON DELETE CASCADE,
    document jsonb NOT NULL
);
CREATE INDEX party_members_party ON party_members (group_id);

CREATE TABLE party_invites (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES parties(id) ON DELETE CASCADE,
    document jsonb NOT NULL
);
CREATE INDEX party_invites_party ON party_invites (group_id);

CREATE TABLE match_results (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);

CREATE TABLE player_stats (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX player_stats_game ON player_stats (group_id);

CREATE TABLE wake_events (
    id text PRIMARY KEY,
    group_id text NOT NULL,
    document jsonb NOT NULL
);
CREATE INDEX wake_events_server ON wake_events (group_id);

CREATE TABLE server_operations (
    id text PRIMARY KEY,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

CREATE TABLE event_outbox (
    id text PRIMARY KEY,
    group_id text NOT NULL DEFAULT '',
    document jsonb NOT NULL
);

-- +goose Down
DROP TABLE event_outbox, server_operations, wake_events, player_stats, match_results,
    party_invites, party_members, parties, players, templates, hostnames, server_members, servers, plans;
