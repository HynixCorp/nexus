-- +goose Up
CREATE TABLE economy_payment_exceptions (
    player_uuid uuid NOT NULL REFERENCES economy_accounts,
    payment_id text NOT NULL,
    order_id uuid NOT NULL,
    reason text NOT NULL,
    observed jsonb NOT NULL,
    expected jsonb NOT NULL,
    first_seen timestamptz NOT NULL,
    last_seen timestamptz NOT NULL,
    PRIMARY KEY (player_uuid, payment_id)
);

-- +goose Down
DROP TABLE economy_payment_exceptions;
