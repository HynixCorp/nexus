package us.jcedeno.nexus.cosmetics;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.tag.standard.StandardTags;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.configuration.ConfigurationSection;

final class Catalog {
    enum Slot {
        KILL_EFFECT(Material.IRON_SWORD), DEATH_EFFECT(Material.BONE), VICTORY(Material.FIREWORK_STAR),
        PROJECTILE_TRAIL(Material.ARROW), WALK_TRAIL(Material.LEATHER_BOOTS), CAGE(Material.GLASS),
        CHAT_COLOR(Material.LIME_DYE), TITLE(Material.NAME_TAG), PET(Material.ALLAY_SPAWN_EGG),
        GADGET(Material.SPYGLASS), EMOTE(Material.NOTE_BLOCK);

        final Material icon;

        Slot(Material icon) {
            this.icon = icon;
        }

        String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        boolean lobbyOnly() {
            return this == WALK_TRAIL || this == PET || this == GADGET || this == EMOTE;
        }
    }

    enum Rarity { COMMON, UNCOMMON, RARE, EPIC, LEGENDARY }

    enum DisplayStyle { COMPANION, HAT }

    record Effect(Particle particle, int count, double spread, Particle.DustOptions dust, String sound) {}

    record Model(DisplayStyle style, Material material, Key key, float scale) {}

    record Item(String id, Slot slot, String name, Rarity rarity, long coins, long gems, Material icon,
                Effect effect, Material cage, TextColor chatColor, TextColor nameColor, Component badge,
                Model model, int cooldownTicks) {}

    private static final Set<Particle> ALLOWED_PARTICLES = EnumSet.of(Particle.ASH, Particle.CHERRY_LEAVES,
        Particle.COPPER_FIRE_FLAME, Particle.DUST, Particle.ELECTRIC_SPARK, Particle.ENCHANT, Particle.END_ROD,
        Particle.FALLING_SPORE_BLOSSOM, Particle.FIREFLY, Particle.FIREWORK, Particle.FLAME, Particle.GLOW,
        Particle.HAPPY_VILLAGER, Particle.HEART, Particle.NOTE, Particle.PALE_OAK_LEAVES, Particle.SMALL_FLAME,
        Particle.SNOWFLAKE, Particle.SOUL, Particle.SOUL_FIRE_FLAME, Particle.WITCH);
    private static final MiniMessage BADGES = MiniMessage.builder()
        .tags(TagResolver.resolver(StandardTags.color(), StandardTags.decorations())).strict(true).build();

    private final Map<String, Item> items;
    private final Map<Slot, List<Item>> slots = new EnumMap<>(Slot.class);

    private Catalog(Map<String, Item> items) {
        this.items = Map.copyOf(items);
        Map<Slot, List<Item>> grouped = new EnumMap<>(Slot.class);
        for (Item item : items.values()) grouped.computeIfAbsent(item.slot(), ignored -> new ArrayList<>()).add(item);
        grouped.forEach((slot, list) -> slots.put(slot, List.copyOf(list)));
    }

    static Catalog load(ConfigurationSection yaml) {
        var rows = section(yaml, "items");
        if (rows.getKeys(false).isEmpty()) throw new IllegalArgumentException("The cosmetic catalog is empty");
        Map<String, Item> items = new LinkedHashMap<>();
        for (String id : rows.getKeys(false)) {
            try {
                if (!id.matches("[a-z0-9]+(?:-[a-z0-9]+)*") || id.length() > 64) {
                    throw new IllegalArgumentException("Invalid product ID");
                }
                items.put(id, readItem(id, section(rows, id)));
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Cosmetic " + id + ": " + error.getMessage(), error);
            }
        }
        return new Catalog(items);
    }

    Item find(String id) {
        return id == null ? null : items.get(id);
    }

    Set<String> ids() {
        return items.keySet();
    }

    List<Item> in(Slot slot) {
        return slots.getOrDefault(slot, List.of());
    }

    static boolean safeCage(Material material) {
        // These full cubes share regular glass's collision, transparency, hardness and blast resistance.
        return material == Material.GLASS || material != null && material.name().endsWith("_STAINED_GLASS");
    }

    private static Item readItem(String id, ConfigurationSection row) {
        var slot = Slot.valueOf(required(row, "slot").toUpperCase(Locale.ROOT));
        var name = required(row, "name");
        var rarity = Rarity.valueOf(required(row, "rarity").toUpperCase(Locale.ROOT));
        long coins = price(row, "coins");
        long gems = price(row, "gems");
        if (coins == 0 && gems == 0) throw new IllegalArgumentException("At least one price is required");

        Material icon = itemMaterial(required(row, "icon"));
        Effect effect = null;
        Material cage = null;
        TextColor chat = null;
        TextColor nameColor = null;
        Component badge = null;
        Model model = null;
        int cooldown = 0;
        switch (slot) {
            case CAGE -> {
                cage = material(required(row, "block"));
                if (!safeCage(cage)) throw new IllegalArgumentException("Cages must use glass or full stained glass");
            }
            case CHAT_COLOR -> {
                chat = color(row, "chat-color");
                nameColor = color(row, "name-color");
            }
            case TITLE -> badge = BADGES.deserialize(required(row, "badge"));
            case PET -> {
                var display = section(row, "display");
                var style = DisplayStyle.valueOf(required(display, "style").toUpperCase(Locale.ROOT));
                var key = Key.key(required(display, "model"));
                if (!key.namespace().equals("minecraft")) throw new IllegalArgumentException("Expected a vanilla item model");
                float scale = (float) number(display, "scale", .2, .85);
                model = new Model(style, itemMaterial(required(display, "material")), key, scale);
            }
            case GADGET, EMOTE -> {
                effect = effect(section(row, "effect"));
                cooldown = integer(row, "cooldown-ticks", 20, 1200);
            }
            default -> {
                effect = effect(section(row, "effect"));
                if ((slot == Slot.WALK_TRAIL || slot == Slot.PROJECTILE_TRAIL) && effect.sound() != null) {
                    throw new IllegalArgumentException("Continuous trails cannot use sound");
                }
            }
        }
        return new Item(id, slot, name, rarity, coins, gems, icon, effect, cage, chat, nameColor, badge, model, cooldown);
    }

    private static Effect effect(ConfigurationSection row) {
        var particle = Particle.valueOf(required(row, "particle"));
        if (!ALLOWED_PARTICLES.contains(particle)) throw new IllegalArgumentException("Unsupported particle " + particle);
        int count = integer(row, "count", 1, 20);
        double spread = number(row, "spread", 0, 0.8);
        Particle.DustOptions dust = null;
        if (particle == Particle.DUST) dust = new Particle.DustOptions(Color.fromRGB(color(row, "color").value()), .8f);
        String sound = row.getString("sound");
        if (sound != null && !sound.matches("minecraft:[a-z0-9_.]+")) {
            throw new IllegalArgumentException("Expected a vanilla sound key");
        }
        return new Effect(particle, count, spread, dust, sound);
    }

    private static Material material(String name) {
        var material = Material.getMaterial(name);
        if (material == null || material.isLegacy() || material.isAir()) {
            throw new IllegalArgumentException("Invalid material " + name);
        }
        return material;
    }

    private static Material itemMaterial(String name) {
        var material = material(name);
        if (!material.isItem()) throw new IllegalArgumentException("Expected an item material");
        return material;
    }

    private static TextColor color(ConfigurationSection row, String key) {
        var value = required(row, key);
        if (!value.matches("#[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Invalid hex color " + key);
        return TextColor.color(Integer.parseInt(value.substring(1), 16));
    }

    private static ConfigurationSection section(ConfigurationSection row, String key) {
        var result = row.getConfigurationSection(key);
        if (result == null) throw new IllegalArgumentException("Missing section " + key);
        return result;
    }

    private static String required(ConfigurationSection row, String key) {
        if (!(row.get(key) instanceof String value) || value.isBlank() || value.length() > 160) {
            throw new IllegalArgumentException("Invalid text for " + key);
        }
        return value;
    }

    private static int integer(ConfigurationSection row, String key, int min, int max) {
        double value = number(row, key, min, max);
        if (value != Math.rint(value)) throw new IllegalArgumentException("Expected an integer for " + key);
        return (int) value;
    }

    private static long price(ConfigurationSection row, String key) {
        if (!row.contains(key)) return 0;
        return integer(row, key, 0, Integer.MAX_VALUE);
    }

    private static double number(ConfigurationSection row, String key, double min, double max) {
        double value = row.getDouble(key, Double.NaN);
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException("Invalid range for " + key);
        }
        return value;
    }
}
