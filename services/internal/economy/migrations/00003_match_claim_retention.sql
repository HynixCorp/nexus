-- +goose Up
CREATE INDEX economy_rewarded_matches_played_at ON economy_rewarded_matches (played_at);

-- +goose Down
DROP INDEX economy_rewarded_matches_played_at;
