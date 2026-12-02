package us.jcedeno.nexus.bridge;

import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;

final class BridgeKit {
    static final String DEFAULT_LAYOUT = "123456";
    private static final int ARROW_SLOT = 9;
    private final BridgeSettings.Kit settings;
    private final NamespacedKey layoutKey;

    BridgeKit(Plugin plugin, BridgeSettings.Kit settings) {
        this.settings = settings;
        layoutKey = new NamespacedKey(plugin, "hotbar");
    }

    static boolean validLayout(String value) {
        return value.matches("[1-9]{6}") && value.chars().distinct().count() == value.length();
    }

    String layout(Player player) {
        String saved = player.getPersistentDataContainer().getOrDefault(layoutKey, PersistentDataType.STRING, DEFAULT_LAYOUT);
        return validLayout(saved) ? saved : DEFAULT_LAYOUT;
    }

    void layout(Player player, String value) {
        player.getPersistentDataContainer().set(layoutKey, PersistentDataType.STRING, value);
    }

    void apply(Player player, Side side, BridgeSettings.Mutator mutator, boolean overtime) {
        var inventory = player.getInventory();
        inventory.clear();
        var layout = layout(player);
        inventory.setItem(slot(layout, 0), ItemStack.of(settings.sword()));
        inventory.setItem(slot(layout, 1), ItemStack.of(settings.bow()));
        inventory.setItem(slot(layout, 2), ItemStack.of(settings.pickaxe()));
        inventory.setItem(slot(layout, 3), ItemStack.of(side.blocks, Math.min(settings.blocks(), side.blocks.getMaxStackSize())));
        if (settings.blocks() > side.blocks.getMaxStackSize()) {
            inventory.setItem(ARROW_SLOT + 1, ItemStack.of(side.blocks, settings.blocks() - side.blocks.getMaxStackSize()));
        }
        inventory.setItem(slot(layout, 4), ItemStack.of(Material.GOLDEN_APPLE, settings.apples()));
        inventory.setHeldItemSlot(slot(layout, 0));
        inventory.setArmorContents(settings.armour().stream().map(material -> armour(material, side)).toArray(ItemStack[]::new));
        inventory.setItem(slot(layout, 5), special(mutator, overtime));
        refillArrow(player);
    }

    void refillArrow(Player player) {
        var inventory = player.getInventory();
        if (inventory.contains(Material.ARROW)) return;
        if (inventory.getItem(ARROW_SLOT) == null) {
            inventory.setItem(ARROW_SLOT, ItemStack.of(Material.ARROW));
        } else {
            inventory.addItem(ItemStack.of(Material.ARROW));
        }
    }

    private static int slot(String layout, int role) {
        return layout.charAt(role) - '1';
    }

    private ItemStack special(BridgeSettings.Mutator mutator, boolean overtime) {
        return switch (mutator) {
            case NONE -> null;
            case WIND -> ItemStack.of(Material.WIND_CHARGE, settings.windCharges());
            case TRIDENT -> {
                var trident = ItemStack.of(Material.TRIDENT);
                trident.addEnchantment(Enchantment.RIPTIDE, settings.riptideLevel());
                yield trident;
            }
            case MACE -> overtime ? ItemStack.of(Material.MACE) : null;
        };
    }

    private ItemStack armour(Material material, Side side) {
        var item = ItemStack.of(material);
        var trimMaterial = side == Side.RED ? settings.redTrim() : settings.blueTrim();
        item.editMeta(ArmorMeta.class, meta -> {
            if (meta instanceof LeatherArmorMeta leather) leather.setColor(side.dye);
            var registries = RegistryAccess.registryAccess();
            var pattern = registries.getRegistry(RegistryKey.TRIM_PATTERN).get(key(settings.trimPattern()));
            var trim = registries.getRegistry(RegistryKey.TRIM_MATERIAL).get(key(trimMaterial));
            if (pattern != null && trim != null) meta.setTrim(new ArmorTrim(trim, pattern));
        });
        return item;
    }

    private static NamespacedKey key(String id) {
        return NamespacedKey.fromString(id.toLowerCase(Locale.ROOT));
    }
}
