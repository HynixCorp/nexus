-- +goose Up
CREATE TABLE economy_accounts (
    player_uuid uuid PRIMARY KEY,
    coins bigint NOT NULL DEFAULT 0 CHECK (coins >= 0),
    gems bigint NOT NULL DEFAULT 0 CHECK (gems >= 0),
    state jsonb NOT NULL DEFAULT '{}'
);
CREATE TABLE economy_operations (
    player_uuid uuid NOT NULL REFERENCES economy_accounts,
    operation_key text NOT NULL,
    fingerprint text NOT NULL,
    receipt jsonb NOT NULL,
    PRIMARY KEY (player_uuid, operation_key)
);
CREATE TABLE economy_journal (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    player_uuid uuid NOT NULL REFERENCES economy_accounts,
    operation_key text NOT NULL,
    actor text NOT NULL,
    reason text NOT NULL,
    coins bigint NOT NULL,
    gems bigint NOT NULL,
    at timestamptz NOT NULL
);
CREATE INDEX economy_journal_account ON economy_journal (player_uuid, at DESC);
CREATE VIEW economy_postings AS
    SELECT id, player_uuid::text AS account, 'coins' AS currency, coins AS amount FROM economy_journal WHERE coins <> 0
    UNION ALL SELECT id, 'treasury', 'coins', -coins FROM economy_journal WHERE coins <> 0
    UNION ALL SELECT id, player_uuid::text, 'gems', gems FROM economy_journal WHERE gems <> 0
    UNION ALL SELECT id, 'treasury', 'gems', -gems FROM economy_journal WHERE gems <> 0;
CREATE TABLE economy_daily_earnings (
    player_uuid uuid NOT NULL REFERENCES economy_accounts,
    day date NOT NULL,
    coins bigint NOT NULL CHECK (coins >= 0),
    PRIMARY KEY (player_uuid, day)
);
CREATE TABLE economy_rewarded_matches (
    result_key text PRIMARY KEY,
    played_at timestamptz NOT NULL
);
CREATE TABLE economy_purchases (
    id uuid PRIMARY KEY,
    player_uuid uuid NOT NULL REFERENCES economy_accounts,
    purchased_at timestamptz NOT NULL,
    data jsonb NOT NULL
);
CREATE INDEX economy_purchases_history ON economy_purchases (player_uuid, purchased_at DESC, id DESC);
CREATE TABLE economy_attribution (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    purchase_id uuid NOT NULL REFERENCES economy_purchases,
    code text NOT NULL,
    currency text NOT NULL,
    gross bigint NOT NULL,
    refunded bigint NOT NULL,
    payout bigint NOT NULL,
    at timestamptz NOT NULL
);
CREATE INDEX economy_attribution_reporting ON economy_attribution (at, code);
CREATE TABLE economy_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    subject text NOT NULL,
    player_uuid uuid NOT NULL REFERENCES economy_accounts
);
CREATE TABLE economy_expirations (
    player_uuid uuid PRIMARY KEY REFERENCES economy_accounts,
    due timestamptz NOT NULL
);
CREATE INDEX economy_expirations_due ON economy_expirations (due);

-- +goose Down
DROP TABLE economy_expirations, economy_outbox, economy_attribution, economy_purchases, economy_daily_earnings, economy_rewarded_matches;
DROP VIEW economy_postings;
DROP TABLE economy_journal, economy_operations, economy_accounts;
