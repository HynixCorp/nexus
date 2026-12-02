-- +goose Up
CREATE TABLE tournament_documents (
    key text PRIMARY KEY,
    body jsonb NOT NULL
);

-- +goose Down
DROP TABLE tournament_documents;
