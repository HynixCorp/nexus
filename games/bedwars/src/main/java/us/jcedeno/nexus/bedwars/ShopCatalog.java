package us.jcedeno.nexus.bedwars;

import static us.jcedeno.nexus.bedwars.BedWarsSettings.material;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionEffect;

/** YAML-backed inventory and upgrade catalog. */
final class ShopCatalog {
    enum Category { BLOCKS, COMBAT, TOOLS, POTIONS, UTILITY }
    enum Kind { NORMAL, TEAM_WOOL, TEAM_GLASS, SWORD, ARMOUR, SHEARS, PICKAXE, AXE, FIREBALL, TNT, TOWER, BRIDGE_EGG, MILK, BREEZE_ROD }
    enum Upgrade { SHARPENED, REINFORCED, MINER, FORGE, HEAL, DRAGON }
    enum Trap { ALARM, BLIND, COUNTER, FATIGUE }
    enum Currency {
        IRON(Material.IRON_INGOT), GOLD(Material.GOLD_INGOT), DIAMONDS(Material.DIAMOND), EMERALDS(Material.EMERALD);

        final Material material;
        Currency(Material material) { this.material = material; }
        String id() { return name().toLowerCase(Locale.ROOT); }
    }

    record Offer(String id, Category category, Material icon, int amount, Currency currency,
                 int price, Kind kind, int tier, Material leggings, String mutator, String enchantment,
                 int level, String effect, int duration, int amplifier) {
        boolean available(BedWarsSettings.Mutator active, long elapsed) {
            return mutator.isBlank() || (matches(active) && elapsed >= active.shopUnlock());
        }

        boolean matches(BedWarsSettings.Mutator active) { return mutator.isBlank() || mutator.equals(active.id()); }

        Material material(ArenaPlan.Colour colour) {
            return switch (kind) {
                case TEAM_WOOL -> colour.block("WOOL");
                case TEAM_GLASS -> colour.block("STAINED_GLASS");
                default -> icon;
            };
        }

        ItemStack item(ArenaPlan.Colour colour) {
            var stack = ItemStack.of(material(colour), amount);
            if (!enchantment.isEmpty()) {
                Enchantment enchant = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(NamespacedKey.minecraft(enchantment));
                stack.addUnsafeEnchantment(Objects.requireNonNull(enchant, enchantment), level);
            }
            if (!effect.isEmpty()) {
                var type = Registry.EFFECT.get(NamespacedKey.minecraft(effect));
                stack.editMeta(PotionMeta.class, meta -> meta.addCustomEffect(new PotionEffect(
                    Objects.requireNonNull(type, effect), duration * 20, amplifier), true));
            }
            return stack;
        }
    }

    record UpgradeOffer(Material icon, List<Integer> solo, List<Integer> other) {
        int price(BedWarsSettings.Mode mode, int tier) {
            var prices = mode == BedWarsSettings.Mode.SOLO ? solo : other;
            return tier < prices.size() ? prices.get(tier) : 0;
        }
    }

    record TrapOffer(Material icon, int duration) {}

    final List<Offer> offers;
    final List<String> quickBuy;
    final Map<Upgrade, UpgradeOffer> upgrades;
    final Map<Trap, TrapOffer> traps;
    private final List<Integer> trapPrices;

    ShopCatalog(ConfigurationSection settings) {
        var items = required(settings, "items");
        offers = items.getKeys(false).stream().map(id -> parse(id, required(items, id))).toList();
        for (var category : Category.values()) {
            if (category(category).size() > 45) throw new IllegalArgumentException("Too many Bed Wars offers in " + category);
        }
        quickBuy = settings.getStringList("quick-buy").stream().filter(id -> find(id) != null).distinct().limit(45).toList();
        var upgradeSection = required(settings, "upgrades");
        upgrades = indexed(Upgrade.class, kind -> {
            var upgrade = required(upgradeSection, key(kind));
            return new UpgradeOffer(material(upgrade, "material"), prices(upgrade, "solo"), prices(upgrade, "other"));
        });
        var trapSection = required(settings, "traps");
        traps = indexed(Trap.class, kind -> {
            var trap = required(trapSection, key(kind));
            return new TrapOffer(material(trap, "material"), Math.clamp(trap.getInt("seconds"), 1, 120));
        });
        trapPrices = prices(trapSection, "prices");
    }

    private static Offer parse(String id, ConfigurationSection item) {
        var category = Category.valueOf(item.getString("category", "").toUpperCase(Locale.ROOT));
        var kind = Kind.valueOf(item.getString("kind", "NORMAL"));
        Material material = material(item, "material");
        Material money = material(item, "currency");
        Currency currency = Arrays.stream(Currency.values()).filter(value -> value.material == money).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown Bed Wars currency " + money));
        int price = item.getInt("price");
        int count = item.getInt("amount", 1);
        if (price < 1 || count < 1 || count > material.getMaxStackSize()) {
            throw new IllegalArgumentException("Invalid price or amount for " + id);
        }
        return new Offer(id, category, material, count, currency, price, kind, item.getInt("tier", 0),
            kind == Kind.ARMOUR ? material(item, "leggings") : null, item.getString("mutator", ""), item.getString("enchantment", ""),
            item.getInt("level", 1), item.getString("effect", ""), item.getInt("duration", 30), item.getInt("amplifier", 0));
    }

    List<Offer> category(Category category) { return offers.stream().filter(offer -> offer.category() == category).toList(); }
    Offer find(String id) { return offers.stream().filter(offer -> offer.id().equals(id)).findFirst().orElse(null); }
    Offer tier(Kind kind, int tier) {
        return offers.stream().filter(offer -> offer.kind() == kind && offer.tier() == tier).findFirst().orElse(null);
    }

    int trapPrice(int queued) { return trapPrices.get(Math.min(queued, trapPrices.size() - 1)); }
    static String key(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }

    private static List<Integer> prices(ConfigurationSection section, String path) {
        var prices = section.getIntegerList(path);
        if (prices.isEmpty() || prices.stream().anyMatch(price -> price < 1)) {
            throw new IllegalArgumentException("Invalid Bed Wars prices at " + section.getCurrentPath() + "." + path);
        }
        return List.copyOf(prices);
    }

    private static ConfigurationSection required(ConfigurationSection source, String key) {
        return Objects.requireNonNull(source.getConfigurationSection(key), "Missing configuration " + key);
    }

    private static <K extends Enum<K>, V> Map<K, V> indexed(Class<K> key, Function<K, V> values) {
        var entries = new EnumMap<K, V>(key);
        for (K kind : key.getEnumConstants()) entries.put(kind, values.apply(kind));
        return Map.copyOf(entries);
    }
}
