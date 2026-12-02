package us.jcedeno.nexus.ctw;

import java.util.List;
import us.jcedeno.nexus.game.GameSettings;

record Rules(String mode, int teamSize, int minimum, int capacity, int seconds, int respawnSeconds,
             int returnSeconds, int protection, int buildHeight, int alertRadius, int alertSeconds,
             int padCooldown, double padLift, double ventLift, int blocks, int food, int arrows, int charges) {
    static final List<String> MODES = List.of("classic", "blitz");

    static Rules load(GameSettings s, int capacity) {
        String mode = s.string("game.mode", "classic");
        if (!MODES.contains(mode)) throw new IllegalArgumentException("Unknown CTW mode " + mode);
        int size = s.integer("teams.size", 8, 1, 8);
        int limit = Math.min(2 * size, capacity > 0 ? capacity : 16);
        if (limit < 2) throw new IllegalArgumentException("CTW requires at least two seats");
        int maximum = s.integer("game.max-players", limit, 2, limit);
        return new Rules(mode, size, s.integer("game.min-players", 2, 2, maximum), maximum,
            s.integer("ctw." + mode + ".seconds", mode.equals("blitz") ? 300 : 900, 1, 3600),
            s.integer("ctw.respawn-seconds", 4, 1, 30), s.integer("ctw.return-seconds", 20, 1, 120),
            s.integer("ctw.spawn-radius", 3, 1, 5), s.integer("ctw.build-height", 10, 2, 24),
            s.integer("ctw.alert-radius", 5, 2, 8), s.integer("ctw.alert-seconds", 8, 1, 60),
            s.integer("ctw.pad-cooldown-ticks", 18, 1, 100), s.integer("ctw.pad-lift-percent", 105, 20, 180) / 100d,
            s.integer("ctw.vent-lift-percent", 75, 20, 180) / 100d, s.integer("ctw.kit.blocks", 48, 1, 64),
            s.integer("ctw.kit.food", 8, 1, 64), s.integer("ctw.kit.arrows", 6, 1, 64),
            s.integer("ctw.kit.wind-charges", 3, 1, 64));
    }

    int wools() { return mode.equals("blitz") ? 1 : 2; }
}
