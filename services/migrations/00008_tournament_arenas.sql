-- +goose Up
CREATE INDEX servers_live_tournament_arenas ON servers (id)
    WHERE left(id, 4) = 'cup-' AND document#>>'{server,settings,tournament.arena}' = id
        AND document->>'retired' IS DISTINCT FROM 'true';

-- +goose Down
DROP INDEX servers_live_tournament_arenas;
