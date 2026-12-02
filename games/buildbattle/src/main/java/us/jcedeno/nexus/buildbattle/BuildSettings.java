package us.jcedeno.nexus.buildbattle;

import us.jcedeno.nexus.game.GameSettings;

record BuildSettings(Mode mode, int capacity, int minimum, int countdown, int ballot, int build,
                     int review, int podium, int highlight, int recent, int voteWeight, int guessTime,
                     int hintInterval, int guessPoints, int minimumGuessPoints, int builderPoints,
                     int guessRounds, PlotRules plot) {
    enum Mode {
        SOLO, TEAMS, PRO, GUESS;

        static Mode parse(String id) {
            return switch (id) {
                case "solo" -> SOLO;
                case "teams" -> TEAMS;
                case "pro" -> PRO;
                case "guess-the-build" -> GUESS;
                default -> throw new IllegalArgumentException("Unknown Build Battle mode: " + id);
            };
        }
    }

    record PlotRules(int size, int floorY, int buildHeight, int redstone, int displays, int fluids, int writesPerTick) {}

    static BuildSettings load(GameSettings settings, int platformCapacity) {
        var mode = Mode.parse(settings.string("game.mode", "solo"));
        int capacity = settings.integer("game.max-players", 16, 2,
            platformCapacity < 2 ? 16 : Math.min(platformCapacity, 16));
        var plot = new PlotRules(
            integer(settings, "plot.size", 24, 12, 40),
            integer(settings, "plot.floor-y", 80, 16, 180),
            integer(settings, "plot.build-height", 24, 8, 48),
            integer(settings, "plot.max-redstone", 32, 0, 128),
            integer(settings, "plot.max-displays", 12, 0, 48),
            integer(settings, "plot.max-fluids", 24, 0, 128),
            integer(settings, "plot.writes-per-tick", 512, 64, 4096));
        int points = integer(settings, "guess.max-points", 12, 1, 100);
        return new BuildSettings(mode, capacity,
            settings.integer("game.min-players", mode == Mode.TEAMS ? 3 : 2, 2, capacity),
            settings.integer("game.countdown-seconds", 8, 1, 90),
            integer(settings, "ballot-seconds", 12, 3, 60),
            mode == Mode.PRO ? integer(settings, "pro-build-seconds", 150, 5, 600)
                : integer(settings, "build-seconds", 240, 5, 600),
            integer(settings, "review-seconds", 12, 3, 35),
            integer(settings, "podium-seconds", 5, 2, 20),
            settings.integer("game.recycle-seconds", 12, 2, 3600),
            integer(settings, "recent-themes", 6, 0, 30),
            integer(settings, "theme-vote-weight", 4, 1, 100),
            integer(settings, "guess.round-seconds", 60, 10, 120),
            integer(settings, "guess.hint-seconds", 12, 2, 60),
            points,
            integer(settings, "guess.min-points", 3, 1, points),
            integer(settings, "guess.builder-points", 2, 0, 50),
            integer(settings, "guess.max-rounds", 16, 1, 16), plot);
    }

    private static int integer(GameSettings settings, String key, int fallback, int min, int max) {
        return settings.integer("buildbattle." + key, fallback, min, max);
    }
}
