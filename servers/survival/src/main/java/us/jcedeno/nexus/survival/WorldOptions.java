package us.jcedeno.nexus.survival;

import java.util.List;
import java.util.Locale;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.World;

/** Reads live Paper values so edits made with vanilla commands appear in the menu. */
final class WorldOptions {
    static final List<String> TOGGLES = List.of("pvp", "tnt", "fire", "mob-griefing", "keep-inventory",
        "daylight", "whitelist", "chat-filter");
    private final SurvivalPlugin plugin;
    volatile boolean filterEnabled;

    WorldOptions(SurvivalPlugin plugin) {
        this.plugin = plugin;
        filterEnabled = plugin.getConfig().getBoolean("world.chat-filter");
    }

    String value(String key) {
        World world = Bukkit.getWorlds().getFirst();
        return switch (key) {
            case "difficulty" -> world.getDifficulty().name().toLowerCase(Locale.ROOT);
            case "border" -> Long.toString(Math.round(world.getWorldBorder().getSize()));
            case "spawn" -> Integer.toString(plugin.getConfig().getInt("world.spawn"));
            case "whitelist" -> Boolean.toString(Bukkit.hasWhitelist());
            case "chat-filter" -> Boolean.toString(filterEnabled);
            case "fire" -> Boolean.toString(world.getGameRuleValue(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER) != 0);
            default -> world.getGameRuleValue(booleanRule(key)).toString();
        };
    }

    void set(String key, String value) {
        switch (key) {
            case "difficulty" -> Bukkit.getWorlds().forEach(w -> w.setDifficulty(Difficulty.valueOf(value.toUpperCase(Locale.ROOT))));
            case "border" -> Bukkit.getWorlds().forEach(w -> w.getWorldBorder().setSize(Integer.parseInt(value)));
            case "spawn" -> plugin.getConfig().set("world.spawn", Integer.parseInt(value));
            case "whitelist" -> Bukkit.setWhitelist(Boolean.parseBoolean(value));
            case "chat-filter" -> {
                filterEnabled = Boolean.parseBoolean(value);
                plugin.getConfig().set("world.chat-filter", filterEnabled);
            }
            case "fire" -> Bukkit.getWorlds().forEach(w -> w.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER,
                Boolean.parseBoolean(value) ? GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER.getDefaultValue() : 0));
            default -> Bukkit.getWorlds().forEach(w -> w.setGameRule(booleanRule(key), Boolean.parseBoolean(value)));
        }
        if (key.equals("chat-filter") || key.equals("spawn")) plugin.persist();
    }

    private static org.bukkit.GameRule<Boolean> booleanRule(String key) {
        return switch (key) {
            case "tnt" -> GameRules.TNT_EXPLODES;
            case "mob-griefing" -> GameRules.MOB_GRIEFING;
            case "pvp" -> GameRules.PVP;
            case "keep-inventory" -> GameRules.KEEP_INVENTORY;
            case "daylight" -> GameRules.ADVANCE_TIME;
            default -> throw new IllegalArgumentException("Unknown world option: " + key);
        };
    }
}
