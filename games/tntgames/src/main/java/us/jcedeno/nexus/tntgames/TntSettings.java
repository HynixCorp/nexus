package us.jcedeno.nexus.tntgames;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.bukkit.Material;
import us.jcedeno.nexus.game.GameSettings;

record TntSettings(TntMode mode, long seed, Arena arena, Rules rules, Tag tag, Breeze breeze,
                   Map<Powerups.Power, Powerups.Rule> powers) {
    enum Pattern { CHECKER, RINGS, MOSAIC }
    record Arena(int radius, int layers, int layerGap, int height, int blocksPerTick, Pattern pattern,
                 List<Material> palette, int powderSnowPercent) {}
    record Rules(int vanishTicks, int campingTicks, int maxTicks, int lives, int hitCooldown,
                 double meleePush, double snowballPush, int snowballs, int snowballsPerBlock, int eggCooldown) {}
    record Tag(int roundTicks, int resetTicks, int tagLockTicks, int playersPerBomb,
               double runnerSpeed, double holderSpeed) {}
    record Breeze(int startTicks, int gustTicks, double radius, double push, double speed) {}

    static TntSettings load(GameSettings settings) {
        TntMode mode = TntMode.parse(settings.string("game.mode", "tntrun"));
        long seed = Long.parseLong(settings.string("tntgames.seed", Long.toString(new Random().nextLong())));
        int layers = integer(settings, "modes." + mode.id + ".layers", mode.running() ? 3 : 1, 1, 6);
        String theme = settings.string("tntgames.arena.theme", "auto");
        var themes = settings.defaults().getConfigurationSection("tntgames.themes");
        if (themes == null || themes.getKeys(false).isEmpty()) {
            throw new IllegalArgumentException("At least one TNT Games arena theme is required");
        }
        if (theme.equals("auto")) {
            var names = themes.getKeys(false).stream().sorted().toList();
            theme = names.get(new Random(seed).nextInt(names.size()));
        }
        var definition = themes.getConfigurationSection(theme);
        if (definition == null) throw new IllegalArgumentException("Unknown TNT Games theme: " + theme);
        var pattern = Pattern.valueOf(definition.getString("pattern", "CHECKER").toUpperCase(Locale.ROOT));
        var palette = definition.getStringList("palette").stream().map(TntSettings::floorMaterial).toList();
        if (palette.isEmpty()) throw new IllegalArgumentException("TNT Games theme has no floor materials: " + theme);
        var arena = new Arena(integer(settings, "arena.radius", 16, 5, 32), layers,
            integer(settings, "arena.layer-gap", 7, 4, 20), integer(settings, "arena.height", 112, 80, 220),
            integer(settings, "arena.blocks-per-tick", 512, 64, 4096), pattern, palette,
            integer(settings, "spleef.powder-snow-percent", 5, 0, 30));
        var rules = new Rules(integer(settings, "run.vanish-ticks", 8, 1, 200),
            integer(settings, "anti-camp-ticks", 220, 20, 72000),
            integer(settings, "match-ticks", 12000, 200, 72000),
            integer(settings, "pvprun.lives", 3, 1, 10), integer(settings, "knockback.hit-cooldown-ticks", 8, 1, 100),
            decimal(settings, "pvprun.knockback", 0.85, 0.1, 2), decimal(settings, "spleef.knockback", 0.65, 0, 2),
            integer(settings, "spleef.snowballs", 4, 0, 16), integer(settings, "spleef.snowballs-per-block", 1, 0, 16),
            integer(settings, "splegg.egg-cooldown-ticks", 6, 1, 100));
        var tag = new Tag(integer(settings, "tag.round-ticks", 500, 40, 2400),
            integer(settings, "tag.reset-ticks", 60, 1, 200), integer(settings, "tag.pass-lock-ticks", 12, 1, 100),
            integer(settings, "tag.players-per-bomb", 5, 2, 24), decimal(settings, "tag.runner-speed", 0.23, 0.1, 0.5),
            decimal(settings, "tag.holder-speed", 0.29, 0.1, 0.5));
        var breeze = new Breeze(integer(settings, "breeze.start-ticks", 500, 0, 72000),
            integer(settings, "breeze.gust-ticks", 80, 20, 2400), decimal(settings, "breeze.radius", 6, 1, 14),
            decimal(settings, "breeze.knockback", 0.6, 0, 2), decimal(settings, "breeze.move-per-tick", 0.14, 0.01, 0.4));
        var powers = new EnumMap<Powerups.Power, Powerups.Rule>(Powerups.Power.class);
        for (var power : Powerups.Power.values()) {
            String path = "powers." + power.id + ".";
            powers.put(power, new Powerups.Rule(integer(settings, path + "cooldown-ticks", 60, 1, 72000),
                integer(settings, path + "uses", -1, -1, 64), decimal(settings, path + "strength", 0.8, 0, 2),
                decimal(settings, path + "lift", 0.5, 0, 1.5), decimal(settings, path + "radius", 5, 1, 14)));
        }
        return new TntSettings(mode, seed, arena, rules, tag, breeze, Map.copyOf(powers));
    }

    @SuppressWarnings("deprecation") // Material still exposes the generic interaction classification.
    private static Material floorMaterial(String name) {
        var material = Material.matchMaterial(name);
        if (material == null || !material.isBlock() || !material.isOccluding() || material.hasGravity()
            || material.isInteractable() || material == Material.TNT || material == Material.MAGMA_BLOCK) {
            throw new IllegalArgumentException("Unsafe TNT Games floor material: " + name);
        }
        return material;
    }

    private static int integer(GameSettings settings, String key, int fallback, int min, int max) {
        return settings.integer("tntgames." + key, fallback, min, max);
    }

    private static double decimal(GameSettings settings, String key, double fallback, double min, double max) {
        double value = Double.parseDouble(settings.string("tntgames." + key, Double.toString(fallback)));
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Invalid TNT Games setting: " + key);
        return Math.clamp(value, min, max);
    }
}
