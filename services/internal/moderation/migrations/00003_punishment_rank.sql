-- +goose Up
-- Records the authority a punishment was issued with: 1 moderator, 2 admin, 3 operator
-- (direct admin credential). Only an equal or higher rank can revoke it. Historical rows
-- issued for a staff player have an unknown rank and require an admin.
ALTER TABLE moderation_punishments ADD COLUMN issuer_rank smallint NOT NULL DEFAULT 2 CHECK (issuer_rank BETWEEN 1 AND 3);
UPDATE moderation_punishments SET issuer_rank = 1 WHERE issued_by LIKE 'moderator:%';
UPDATE moderation_punishments SET issuer_rank = 3 WHERE issued_by LIKE 'admin:%';

-- +goose Down
ALTER TABLE moderation_punishments DROP COLUMN issuer_rank;
