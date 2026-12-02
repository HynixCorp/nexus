-- +goose Up
ALTER TABLE growth_event_ids ADD COLUMN player uuid, ADD COLUMN day date NOT NULL DEFAULT (now() AT TIME ZONE 'UTC')::date;
CREATE INDEX growth_event_ids_day ON growth_event_ids(day);
CREATE INDEX growth_event_ids_player ON growth_event_ids(player);
CREATE INDEX growth_activity_player ON growth_activity(player, day);
CREATE INDEX growth_outbox_player ON growth_outbox(player);
CREATE INDEX growth_referral_referrer ON growth_state((value->>'Referrer')) WHERE key >= 'referral:' AND key < 'referral;';
ALTER TABLE growth_first_activity ALTER COLUMN day DROP NOT NULL;

-- Vote replay keys are already present in growth_event_ids.
DELETE FROM growth_state WHERE key >= 'vote:' AND key < 'vote;';
DELETE FROM growth_state WHERE key >= 'shoutout:' AND key < 'shoutout;';

CREATE TABLE growth_retention (
    singleton boolean PRIMARY KEY CHECK (singleton),
    cutoff date NOT NULL
);
CREATE TABLE growth_activity_daily (
    day date PRIMARY KEY,
    dau bigint NOT NULL,
    wau bigint NOT NULL,
    mau bigint NOT NULL,
    first_seen bigint NOT NULL,
    d1 double precision,
    d7 double precision,
    d30 double precision,
    checkouts bigint NOT NULL,
    payers bigint NOT NULL,
    votes bigint NOT NULL,
    referrals bigint NOT NULL,
    joins bigint NOT NULL
);

-- +goose Down
INSERT INTO growth_state(key, value) SELECT id, 'true'::jsonb FROM growth_event_ids
WHERE id >= 'vote:' AND id < 'vote;' ON CONFLICT DO NOTHING;
DROP TABLE growth_activity_daily, growth_retention;
DELETE FROM growth_first_activity WHERE day IS NULL;
ALTER TABLE growth_first_activity ALTER COLUMN day SET NOT NULL;
DROP INDEX growth_referral_referrer, growth_outbox_player, growth_activity_player,
    growth_event_ids_player, growth_event_ids_day;
ALTER TABLE growth_event_ids DROP COLUMN player, DROP COLUMN day;
