-- +goose Up
ALTER TABLE tournament_documents
    ADD COLUMN cup_state integer GENERATED ALWAYS AS ((body->'Tournament'->>'status')::integer) STORED,
    ADD COLUMN cup_work_at bigint GENERATED ALWAYS AS (
        CASE WHEN body ? 'Tournament' THEN CASE
            WHEN body->>'Outbox' NOT IN ('null', '[]') OR (body->'Tournament'->>'status')::integer = 3 THEN 0
            WHEN COALESCE((body->'Tournament'->>'status')::integer, 0) NOT IN (4, 5)
                THEN COALESCE((body#>>'{Tournament,rules,starts_at,seconds}')::bigint, 0)
        END END
    ) STORED,
    ADD COLUMN cup_closed_at bigint GENERATED ALWAYS AS (
        CASE WHEN (body->'Tournament'->>'status')::integer IN (4, 5)
            AND (body->>'Outbox' IS NULL OR body->>'Outbox' = '[]')
        THEN COALESCE((body->>'ClosedAt')::bigint, (body#>>'{Tournament,rules,starts_at,seconds}')::bigint, 0)
        END
    ) STORED;

CREATE INDEX tournament_cup_work ON tournament_documents (cup_work_at) WHERE cup_work_at IS NOT NULL;
CREATE INDEX tournament_cup_retention ON tournament_documents (cup_closed_at) WHERE cup_closed_at IS NOT NULL;
CREATE INDEX tournament_cup_creator ON tournament_documents ((body->>'Host'), ((body->>'CreatedAt')::bigint))
    WHERE body ? 'Host';
CREATE INDEX tournament_cup_funder ON tournament_documents ((body->>'Funder'), ((body->>'CreatedAt')::bigint))
    WHERE body ? 'Funder';
CREATE INDEX tournament_cup_public ON tournament_documents (key COLLATE "C") WHERE body ? 'Tournament';

-- +goose Down
DROP INDEX tournament_cup_work, tournament_cup_retention, tournament_cup_creator, tournament_cup_funder, tournament_cup_public;
ALTER TABLE tournament_documents DROP COLUMN cup_state, DROP COLUMN cup_work_at, DROP COLUMN cup_closed_at;
