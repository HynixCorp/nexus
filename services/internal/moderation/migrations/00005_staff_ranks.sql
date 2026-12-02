-- +goose Up
-- Staff ranks come from the shared role catalog and are spaced so a new level fits
-- between two others: 10 helper, 20 moderator, 30 senior moderator, 40 admin,
-- 50 owner, 60 operator (direct admin credential). Rows written before this
-- migration used 1 moderator, 2 admin and 3 operator; remap them so their
-- revocation requirement keeps its meaning.
ALTER TABLE moderation_punishments DROP CONSTRAINT IF EXISTS moderation_punishments_issuer_rank_check;
UPDATE moderation_punishments SET issuer_rank = CASE issuer_rank WHEN 1 THEN 20 WHEN 2 THEN 40 WHEN 3 THEN 60 ELSE issuer_rank END;
ALTER TABLE moderation_punishments ALTER COLUMN issuer_rank SET DEFAULT 40;
ALTER TABLE moderation_punishments ADD CONSTRAINT moderation_punishments_issuer_rank_check CHECK (issuer_rank BETWEEN 1 AND 100);

-- +goose Down
-- Senior moderator and owner ranks have no earlier equivalent and map to admin, the
-- stricter of the two neighbours; helper maps to moderator.
ALTER TABLE moderation_punishments DROP CONSTRAINT moderation_punishments_issuer_rank_check;
UPDATE moderation_punishments SET issuer_rank = CASE WHEN issuer_rank >= 60 THEN 3 WHEN issuer_rank >= 30 THEN 2 ELSE 1 END;
ALTER TABLE moderation_punishments ALTER COLUMN issuer_rank SET DEFAULT 2;
ALTER TABLE moderation_punishments ADD CONSTRAINT moderation_punishments_issuer_rank_check CHECK (issuer_rank BETWEEN 1 AND 3);
