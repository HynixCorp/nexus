-- +goose Up
CREATE INDEX progression_session_receipt_age
    ON progression_documents (((data #>> '{}') COLLATE "C")) WHERE kind='session';
CREATE INDEX progression_session_day_age
    ON progression_documents (id) WHERE kind='session-day';

-- +goose Down
DROP INDEX progression_session_day_age;
DROP INDEX progression_session_receipt_age;
