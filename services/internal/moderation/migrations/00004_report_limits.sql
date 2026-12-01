-- +goose Up
-- Serves the per-reporter rate limit and duplicate window checked when a report is filed.
CREATE INDEX moderation_reports_reporter ON moderation_reports (reporter_uuid, created_at DESC);

-- +goose Down
DROP INDEX moderation_reports_reporter;
