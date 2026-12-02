package us.jcedeno.nexus.meetup;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.datacomponent.item.consumable.ConsumeEffect;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.game.kit.KitRoller;

/** Converts configured equipment rolls to actual loadouts and preview items. */
final class MeetupKits {
    private enum Gear {
        HELMET(Enchantment.PROTECTION), CHESTPLATE(Enchantment.PROTECTION),
        LEGGINGS(Enchantment.PROTECTION), BOOTS(Enchantment.PROTECTION),
        SWORD(Enchantment.SHARPNESS), BOW(Enchantment.POWER);

        final Enchantment enchant;

        Gear(Enchantment enchant) {
            this.enchant = enchant;
        }
    }

    private record Item(Material material, int amount, Gear gear, int level, boolean head) {
        ItemStack stack(Component goldenHead, int headRegen) {
            ItemStack item = ItemStack.of(material, amount);
            if (gear != null && level > 0) item.addEnchantment(enchantment(gear, material), level);
            if (head) {
                item.editMeta(meta -> meta.displayName(goldenHead));
                // Reuse vanilla golden-apple timing and sound, with stronger regeneration.
                Consumable standard = item.getData(DataComponentTypes.CONSUMABLE);
                if (standard == null) throw new IllegalStateException("Golden apple has no consumption data");
                item.setData(DataComponentTypes.CONSUMABLE, Consumable.consumable()
                    .consumeSeconds(standard.consumeSeconds()).animation(standard.animation())
                    .sound(standard.sound()).hasConsumeParticles(standard.hasConsumeParticles())
                    .addEffect(ConsumeEffect.applyStatusEffects(List.of(
                        new PotionEffect(PotionEffectType.REGENERATION, headRegen * 20, 1),
                        new PotionEffect(PotionEffectType.ABSORPTION, 2400, 0)), 1)));
            }
            return item;
        }
    }

    record Loadout(List<ItemStack> armor, List<ItemStack> items) {
        void equip(Player player) {
            var inventory = player.getInventory();
            inventory.clear();
            inventory.setArmorContents(armor.reversed().toArray(ItemStack[]::new));
            inventory.setStorageContents(items.toArray(ItemStack[]::new));
            inventory.setHeldItemSlot(0);
        }
    }

    private final KitRoller<Item> roller;
    private final List<Item> supplies;
    private final MeetupSettings settings;

    MeetupKits(ConfigurationSection yaml, MeetupSettings settings) {
        this.settings = settings;
        List<List<KitRoller.Choice<Item>>> groups = new ArrayList<>();
        for (Gear gear : Gear.values()) {
            String key = gear.name().toLowerCase(java.util.Locale.ROOT);
            var group = yaml.getMapList(key).stream().map(row -> new KitRoller.Choice<>(
                readItem(row, gear), integer(row, "points", -1), integer(row, "weight", 1))).toList();
            if (gear == Gear.BOW && group.stream().map(KitRoller.Choice::points).distinct().count() > 1) {
                throw new IllegalArgumentException("Bow options must cost the same for Bowless");
            }
            groups.add(group);
        }
        roller = new KitRoller<>(groups, yaml.getInt("budget"));
        supplies = yaml.getMapList("supplies").stream().map(row -> readItem(row, null)).toList();
        if (supplies.size() + 2 + settings.soupCount() > 36) {
            throw new IllegalArgumentException("Kit supplies exceed available inventory slots");
        }
    }

    Loadout roll(long seed, Scenario scenario, Component name) {
        List<ItemStack> armor = new ArrayList<>();
        List<ItemStack> items = new ArrayList<>();
        for (var choice : roller.roll(new java.util.Random(seed))) {
            Item item = choice.value();
            if (scenario != null && scenario.blocks(item.material())) continue;
            var stack = item.stack(name, settings.headRegen());
            if (item.gear().ordinal() < Gear.SWORD.ordinal()) armor.add(stack);
            else items.add(stack);
        }
        for (Item item : supplies) {
            if (scenario == null || !scenario.blocks(item.material())) items.add(item.stack(name, settings.headRegen()));
        }
        if (scenario == Scenario.SOUP) {
            for (int i = 0; i < settings.soupCount(); i++) items.add(ItemStack.of(Material.MUSHROOM_STEW));
        }
        return new Loadout(List.copyOf(armor), List.copyOf(items));
    }

    private static Item readItem(Map<?, ?> row, Gear gear) {
        Material material = Material.matchMaterial(String.valueOf(row.get("item")));
        int amount = integer(row, "amount", 1);
        int level = integer(row, "level", 0);
        boolean head = Boolean.TRUE.equals(row.get("head"));
        if (material == null || !material.isItem() || material.isAir() || amount < 1
                || amount > material.getMaxStackSize() || (head && (material != Material.GOLDEN_APPLE || gear != null))) {
            throw new IllegalArgumentException("Invalid kit item " + row);
        }
        if (gear != null && (amount != 1 || !matches(gear, material) || level < 0 || level > enchantment(gear, material).getMaxLevel())) {
            throw new IllegalArgumentException("Invalid " + gear + " option " + row);
        }
        return new Item(material, amount, gear, level, head);
    }

    private static Enchantment enchantment(Gear gear, Material material) {
        return switch (material) {
            case MACE -> Enchantment.DENSITY;
            case CROSSBOW -> Enchantment.QUICK_CHARGE;
            default -> gear.enchant;
        };
    }

    private static boolean matches(Gear gear, Material material) {
        return switch (gear) {
            case BOW -> material == Material.BOW || material == Material.CROSSBOW;
            case SWORD -> material == Material.MACE || material.name().endsWith("_SWORD");
            default -> material.name().endsWith("_" + gear.name());
        };
    }

    private static int integer(Map<?, ?> row, String key, int fallback) {
        Object value = row.get(key);
        return value == null ? fallback : Integer.parseInt(value.toString());
    }
}
