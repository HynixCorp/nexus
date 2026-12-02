package us.jcedeno.nexus.walls;

import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.GameSettings;

record Rules(String mode, int teamSize, int capacity, int minimum, int radius, int height,
             int prep, int shrink, int finalWidth, int dropBudget, Material core, GameSettings settings) {
    static final List<String> MODES = List.of("classic", "classes");

    static Rules load(ConfigurationSection yaml, Map<String, String> overrides, int slots, boolean custom) {
        var s = new GameSettings(overrides, yaml);
        String mode = s.string("game.mode", "classic");
        if (!MODES.contains(mode)) throw new IllegalArgumentException("Unknown Walls mode " + mode);
        int size = mode.equals("classes") ? s.integer("teams.size", 10, 1, 10) : 4;
        int limit = Math.min(size * 4, slots > 0 ? slots : size * 4);
        if (limit < 2) throw new IllegalArgumentException("Walls needs at least two seats");
        int capacity = s.integer("game.max-players", limit, 2, limit);
        int radius = s.integer("walls.arena-radius", 40, 24, 64);
        var core = Material.valueOf(s.string("walls.core-material", "OCHRE_FROGLIGHT"));
        if (!core.isSolid() || core.getHardness() < 0) throw new IllegalArgumentException("Core must be breakable and solid");
        return new Rules(mode, size, capacity, s.integer("game.min-players", custom ? 2 : 4, 2, capacity),
            radius, s.integer("walls.wall-height", 20, 8, 48), s.integer("walls.prep-seconds", 600, 1, 3600),
            s.integer("walls.border-seconds", 360, 1, 3600), s.integer("walls.final-width", 9, 3, radius),
            s.integer("walls.drop-columns-per-tick", 6, 1, 40), core, s);
    }

    boolean classes() { return mode.equals("classes"); }
}
