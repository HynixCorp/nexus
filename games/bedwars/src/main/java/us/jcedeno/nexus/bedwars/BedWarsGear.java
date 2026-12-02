package us.jcedeno.nexus.bedwars;

import static us.jcedeno.nexus.bedwars.ShopCatalog.*;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.inventory.meta.trim.TrimPattern;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/** Permanent equipment and the item identity used for special shop products. */
final class BedWarsGear {
    static final class Loadout {
        int armour;
        int pickaxe;
        int axe;
        boolean shears;

        void downgrade() {
            if (pickaxe > 1) pickaxe--;
            if (axe > 1) axe--;
        }

        int tier(Kind kind) {
            return switch (kind) {
                case PICKAXE -> pickaxe;
                case AXE -> axe;
                case ARMOUR -> armour;
                case SHEARS -> shears ? 1 : 0;
                default -> 0;
            };
        }

        void equip(Offer offer) {
            switch (offer.kind()) {
                case PICKAXE -> pickaxe = offer.tier();
                case AXE -> axe = offer.tier();
                case ARMOUR -> armour = offer.tier();
                case SHEARS -> shears = true;
                default -> { }
            }
        }
    }

    private final NamespacedKey kind;
    private final ShopCatalog catalog;

    BedWarsGear(Plugin plugin, ShopCatalog catalog) {
        kind = new NamespacedKey(plugin, "shop_item");
        this.catalog = catalog;
    }

    ItemStack item(Offer offer, ArenaPlan.Colour colour) {
        ItemStack stack = offer.item(colour);
        if (offer.kind() != Kind.NORMAL && offer.kind() != Kind.TEAM_WOOL && offer.kind() != Kind.TEAM_GLASS) {
            mark(stack, offer.kind());
        }
        return stack;
    }

    private ItemStack mark(ItemStack stack, Kind value) {
        stack.editPersistentDataContainer(pdc -> pdc.set(kind, PersistentDataType.STRING, value.name()));
        if (bound(stack)) stack.editMeta(meta -> meta.setUnbreakable(true));
        return stack;
    }

    boolean is(ItemStack stack, Kind expected) {
        return stack != null && expected.name().equals(stack.getPersistentDataContainer().get(kind, PersistentDataType.STRING));
    }

    boolean bound(ItemStack item) {
        return is(item, Kind.PICKAXE) || is(item, Kind.AXE) || is(item, Kind.SHEARS) || is(item, Kind.SWORD)
            || is(item, Kind.ARMOUR);
    }

    void spawn(Player player, Loadout loadout, ArenaPlan.Colour colour, TeamProgress upgrades) {
        var inventory = player.getInventory();
        inventory.clear();
        inventory.addItem(mark(ItemStack.of(Material.WOODEN_SWORD), Kind.SWORD));
        for (Kind type : new Kind[]{Kind.PICKAXE, Kind.AXE, Kind.SHEARS}) {
            var offer = type == Kind.SHEARS && loadout.shears ? catalog.find("shears") : catalog.tier(type, loadout.tier(type));
            if (offer != null) inventory.addItem(item(offer, colour));
        }
        armour(player, loadout, colour, upgrades.level(Upgrade.REINFORCED));
        sharpen(player, upgrades);
    }

    void armour(Player player, Loadout loadout, ArenaPlan.Colour colour, int protection) {
        var inventory = player.getInventory();
        var offer = catalog.tier(Kind.ARMOUR, loadout.armour);
        inventory.setItem(EquipmentSlot.HEAD, armour(Material.LEATHER_HELMET, colour, protection));
        inventory.setItem(EquipmentSlot.CHEST, armour(Material.LEATHER_CHESTPLATE, colour, protection));
        inventory.setItem(EquipmentSlot.LEGS, armour(offer == null ? Material.LEATHER_LEGGINGS : offer.leggings(), colour, protection));
        inventory.setItem(EquipmentSlot.FEET, armour(offer == null ? Material.LEATHER_BOOTS : offer.icon(), colour, protection));
    }

    private ItemStack armour(Material material, ArenaPlan.Colour colour, int protection) {
        var item = mark(ItemStack.of(material), Kind.ARMOUR);
        item.editMeta(meta -> {
            if (meta instanceof LeatherArmorMeta dyed) dyed.setColor(colour.dye.getColor());
            if (meta instanceof ArmorMeta trimmed) {
                var accent = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(colour.trim));
                if (accent != null) trimmed.setTrim(new ArmorTrim(accent, TrimPattern.SENTRY));
            }
            if (protection > 0) meta.addEnchant(Enchantment.PROTECTION, protection, true);
        });
        return item;
    }

    void sharpen(Player player, TeamProgress upgrades) {
        if (upgrades.level(Upgrade.SHARPENED) == 0) return;
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            var item = inventory.getItem(slot);
            if (item != null && item.getType().name().endsWith("_SWORD") && !item.containsEnchantment(Enchantment.SHARPNESS)) {
                item.addUnsafeEnchantment(Enchantment.SHARPNESS, 1);
                inventory.setItem(slot, item);
            }
        }
    }
}
