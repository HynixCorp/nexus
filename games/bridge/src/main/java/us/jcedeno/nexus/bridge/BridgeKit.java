package us.jcedeno.nexus.bridge;

import com.google.protobuf.ByteString;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;

final class BridgeKit {
    static final String DEFAULT_LAYOUT = "123456";
    private static final int ARROW_SLOT = 9;
    private final BridgeSettings.Kit settings;
    private final NamespacedKey legacyKey;
    private final Map<UUID, String> layouts = new HashMap<>();
    private final Map<UUID, String> savedLayouts = new HashMap<>();
    private PaperPreferences.Watch watch;

    BridgeKit(Plugin plugin, BridgeSettings.Kit settings) {
        this.settings = settings;
        legacyKey = new NamespacedKey(plugin, "hotbar");
    }

    static boolean validLayout(String value) {
        return value.matches("[1-9]{6}") && value.chars().distinct().count() == value.length();
    }

    void bind(Plugin plugin, PaperPreferences preferences) {
        if (preferences != null) {
            watch = preferences.watch(plugin, "bridge.hotbar", this::loaded, (player, failure) -> {});
        }
    }

    private void loaded(Player player, ListPreferencesResponse state) {
        var id = player.getUniqueId();
        var saved = state.getDocumentsList().stream().filter(doc -> doc.getSlot() == 0).findFirst();
        savedLayouts.remove(id);
        if (saved.isPresent()) {
            String value = saved.orElseThrow().getData().toStringUtf8();
            if (validLayout(value)) {
                savedLayouts.put(id, value);
                player.getPersistentDataContainer().remove(legacyKey);
            }
        } else {
            String old = legacy(player);
            if (old != null && !layouts.containsKey(id)) save(player, old);
        }
    }

    boolean loaded(Player player) {
        return watch == null || watch.snapshot(player).isPresent();
    }

    String layout(Player player) {
        String current = layouts.get(player.getUniqueId());
        if (current == null) current = watch == null ? legacy(player) : savedLayouts.get(player.getUniqueId());
        return current == null ? DEFAULT_LAYOUT : current;
    }

    CompletableFuture<?> save(Player player, String value) {
        layouts.put(player.getUniqueId(), value);
        if (watch == null) return CompletableFuture.completedFuture(null);
        return watch.save(player, 0, ByteString.copyFromUtf8(value)).thenAccept(saved -> {
            if (player.isOnline()) player.getPersistentDataContainer().remove(legacyKey);
        });
    }

    private String legacy(Player player) {
        var data = player.getPersistentDataContainer();
        String value = data.has(legacyKey, PersistentDataType.STRING)
            ? data.get(legacyKey, PersistentDataType.STRING) : null;
        return value != null && validLayout(value) ? value : null;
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
