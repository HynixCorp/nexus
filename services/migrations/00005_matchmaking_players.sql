-- +goose Up
SELECT id FROM matchmaking_lock WHERE id=1 FOR UPDATE;

CREATE TABLE matchmaking_players (
    id text PRIMARY KEY,
    group_id text NOT NULL REFERENCES matchmaking_tickets(id) ON DELETE CASCADE,
    document jsonb NOT NULL
);
CREATE INDEX matchmaking_players_ticket ON matchmaking_players (group_id);

INSERT INTO matchmaking_players (id, group_id, document)
SELECT player->>'uuid', ticket.id, '{}'::jsonb
FROM matchmaking_tickets AS ticket
CROSS JOIN LATERAL jsonb_array_elements(ticket.document->'Players') AS player;

UPDATE matchmaking_tickets
SET group_id = (document->>'Game') || ':' || (document->>'Mode') || ':' || (document->>'Region');
CREATE INDEX matchmaking_waiting_order ON matchmaking_tickets (group_id, ((document->>'Order')::bigint))
    WHERE document->>'Assignment' IS NULL;

UPDATE matchmaking_reservations SET group_id = document->>'Server';
CREATE INDEX matchmaking_reservations_server ON matchmaking_reservations (group_id);

ALTER TABLE matchmaking_lock ADD COLUMN ticket_count integer NOT NULL DEFAULT 0;
ALTER TABLE matchmaking_lock ADD COLUMN last_order bigint NOT NULL DEFAULT 0;
UPDATE matchmaking_lock SET (ticket_count, last_order) = (
    SELECT count(*), COALESCE(max((document->>'Order')::bigint), 0) FROM matchmaking_tickets
);

-- Keep rows written by pre-upgrade replicas indexed during rolling upgrades.
-- +goose StatementBegin
CREATE FUNCTION index_matchmaking_group() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'matchmaking_tickets' THEN
        NEW.group_id := (NEW.document->>'Game') || ':' || (NEW.document->>'Mode') || ':' || (NEW.document->>'Region');
    ELSE
        NEW.group_id := NEW.document->>'Server';
    END IF;
    RETURN NEW;
END;
$$;
-- +goose StatementEnd

CREATE TRIGGER matchmaking_ticket_group BEFORE INSERT OR UPDATE ON matchmaking_tickets
FOR EACH ROW EXECUTE FUNCTION index_matchmaking_group();
CREATE TRIGGER matchmaking_reservation_group BEFORE INSERT OR UPDATE ON matchmaking_reservations
FOR EACH ROW EXECUTE FUNCTION index_matchmaking_group();

-- +goose StatementBegin
CREATE FUNCTION index_matchmaking_ticket() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO matchmaking_players (id, group_id, document)
        SELECT player->>'uuid', NEW.id, '{}'::jsonb
        FROM jsonb_array_elements(NEW.document->'Players') AS player;
        UPDATE matchmaking_lock SET ticket_count = ticket_count + 1,
            last_order = GREATEST(last_order, (NEW.document->>'Order')::bigint)
        WHERE id = 1;
    ELSE
        UPDATE matchmaking_lock SET ticket_count = ticket_count - 1 WHERE id = 1;
    END IF;
    RETURN NULL;
END;
$$;
-- +goose StatementEnd

CREATE TRIGGER matchmaking_ticket_count
AFTER INSERT OR DELETE ON matchmaking_tickets
FOR EACH ROW EXECUTE FUNCTION index_matchmaking_ticket();

-- +goose Down
DROP TRIGGER matchmaking_ticket_count ON matchmaking_tickets;
DROP FUNCTION index_matchmaking_ticket();
DROP TRIGGER matchmaking_ticket_group ON matchmaking_tickets;
DROP TRIGGER matchmaking_reservation_group ON matchmaking_reservations;
DROP FUNCTION index_matchmaking_group();
ALTER TABLE matchmaking_lock DROP COLUMN ticket_count, DROP COLUMN last_order;
DROP INDEX matchmaking_reservations_server;
DROP INDEX matchmaking_waiting_order;
DROP TABLE matchmaking_players;
