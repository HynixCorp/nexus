-- +goose Up
CREATE TABLE progression_streak_outcomes (
    player text NOT NULL,
    game text NOT NULL,
    mode text NOT NULL,
    event_at timestamptz NOT NULL,
    match_id text NOT NULL,
    won boolean NOT NULL,
    PRIMARY KEY (player, match_id)
);
CREATE INDEX progression_streak_game_order
    ON progression_streak_outcomes (player, game, event_at, match_id);
CREATE INDEX progression_streak_mode_order
    ON progression_streak_outcomes (player, game, mode, event_at, match_id);

-- +goose Down
DROP TABLE progression_streak_outcomes;
