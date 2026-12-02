-- +goose Up
ALTER TABLE moderation_reports ADD COLUMN notes jsonb NOT NULL DEFAULT '[]'::jsonb;
CREATE INDEX moderation_reports_target ON moderation_reports (target_uuid, id DESC);
ALTER TABLE moderation_audit ADD COLUMN detail text NOT NULL DEFAULT '';

-- +goose Down
ALTER TABLE moderation_audit DROP COLUMN detail;
DROP INDEX moderation_reports_target;
ALTER TABLE moderation_reports DROP COLUMN notes;
