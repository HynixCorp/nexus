-- +goose Up
CREATE SEQUENCE preference_document_version AS bigint;

CREATE TABLE preference_documents (
    owner_key text NOT NULL,
    namespace text NOT NULL CHECK (length(namespace) BETWEEN 1 AND 80),
    slot integer NOT NULL CHECK (slot >= 0 AND slot < 32),
    data bytea NOT NULL CHECK (octet_length(data) <= 16384),
    version bigint NOT NULL DEFAULT nextval('preference_document_version'),
    PRIMARY KEY (owner_key, namespace, slot)
);

-- +goose Down
DROP TABLE preference_documents;
DROP SEQUENCE preference_document_version;
