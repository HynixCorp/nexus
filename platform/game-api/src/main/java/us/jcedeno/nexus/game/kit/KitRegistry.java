package us.jcedeno.nexus.game.kit;

import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.potion.*;
import us.jcedeno.nexus.game.loot.*;
import static us.jcedeno.nexus.game.loot.LootTable.section;

/** Loads kits from a YAML mapping keyed by id. Each kit has a random-selection weight. */
public final class KitRegistry {
    private final Map<String, Kit> kits;
    private final WeightedPool<Kit> distribution;
    public KitRegistry(ConfigurationSection root) {
        var parsed = new LinkedHashMap<String, Kit>();
        var entries = new ArrayList<WeightedPool.Entry<Kit>>();
        for (String id : root.getKeys(false)) {
            var node = section(root, id);
            var items = new HashMap<Integer, ItemRoll>();
            var armor = new EnumMap<EquipmentSlot, ItemRoll>(EquipmentSlot.class);
            var effects = new ArrayList<PotionEffect>();
            var contents = node.getConfigurationSection("items");
            if (contents != null) for (String slot : contents.getKeys(false))
                items.put(Integer.parseInt(slot), ItemRoll.read(section(contents, slot)));
            var equipment = node.getConfigurationSection("armor");
            if (equipment != null) for (String slot : equipment.getKeys(false))
                armor.put(EquipmentSlot.valueOf(slot.toUpperCase(Locale.ROOT)), ItemRoll.read(section(equipment, slot)));
            var potions = node.getConfigurationSection("effects");
            if (potions != null) for (String name : potions.getKeys(false)) {
                NamespacedKey key = NamespacedKey.fromString(name);
                var effect = key == null ? null : Registry.MOB_EFFECT.get(key);
                if (effect == null) throw new IllegalArgumentException("Unknown effect " + name);
                var options = section(potions, name);
                int level = options.getInt("level", 1);
                int duration = options.getInt("ticks", 200);
                if (level < 1 || level > 256 || duration < 1) throw new IllegalArgumentException("Invalid effect " + name);
                effects.add(new PotionEffect(effect, duration, level - 1));
            }
            var kit = new Kit(id, items, armor, effects);
            parsed.put(id, kit);
            entries.add(new WeightedPool.Entry<>(kit, node.getInt("weight", 1)));
        }
        kits = Collections.unmodifiableMap(parsed);
        distribution = new WeightedPool<>(entries);
    }

    public Optional<Kit> get(String id) { return Optional.ofNullable(kits.get(id)); }
    public Collection<Kit> all() { return kits.values(); }
    public Kit random(RandomGenerator random) { return distribution.draw(random); }
}
