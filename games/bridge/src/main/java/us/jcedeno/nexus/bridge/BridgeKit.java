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
    private final Map<Slot, String> edits = new HashMap<>();
    private final Map<UUID, ListPreferencesResponse> saved = new HashMap<>();
    private final Map<UUID, Integer> selections = new HashMap<>();
    private PaperPreferences.Watch watch;

    private record Slot(UUID player, int index) {}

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
        saved.put(id, state);
        if (selected(player) >= state.getWritableSlots()) selections.remove(id);
        var first = state.getDocumentsList().stream().filter(doc -> doc.getSlot() == 0).findFirst();
        if (first.isPresent() && validLayout(first.orElseThrow().getData().toStringUtf8())) {
            player.getPersistentDataContainer().remove(legacyKey);
        } else if (first.isEmpty() && state.getWritableSlots() > 0) {
            String old = legacy(player);
            if (old != null && !edits.containsKey(new Slot(id, 0))) save(player, 0, old);
        }
    }

    int writableSlots(Player player) {
        return watch == null ? 1 : watch.snapshot(player).map(ListPreferencesResponse::getWritableSlots).orElse(0);
    }

    int selected(Player player) {
        return selections.getOrDefault(player.getUniqueId(), 0);
    }

    boolean select(Player player, int slot) {
        if (slot < 0 || slot >= writableSlots(player)) return false;
        selections.put(player.getUniqueId(), slot);
        return true;
    }

    void quit(Player player) {
        if (watch == null) return;
        var id = player.getUniqueId();
        selections.remove(id);
        saved.remove(id);
        edits.keySet().removeIf(slot -> slot.player().equals(id));
    }

    String layout(Player player) {
        var id = player.getUniqueId();
        int slot = selected(player);
        String edited = edits.get(new Slot(id, slot));
        if (edited != null) return edited;
        if (watch == null) {
            String old = legacy(player);
            return old == null ? DEFAULT_LAYOUT : old;
        }
        var state = saved.get(id);
        return state == null ? DEFAULT_LAYOUT : state.getDocumentsList().stream()
            .filter(doc -> doc.getSlot() == slot)
            .map(doc -> doc.getData().toStringUtf8())
            .filter(BridgeKit::validLayout)
            .findFirst().orElse(DEFAULT_LAYOUT);
    }

    CompletableFuture<?> save(Player player, String value) {
        int slot = selected(player);
        if (slot >= writableSlots(player) || !validLayout(value)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid layout or preference slot"));
        }
        return save(player, slot, value);
    }

    private CompletableFuture<?> save(Player player, int slot, String value) {
        edits.put(new Slot(player.getUniqueId(), slot), value);
        if (watch == null) return CompletableFuture.completedFuture(null);
        return watch.save(player, slot, ByteString.copyFromUtf8(value)).thenAccept(receipt -> {
            if (slot == 0 && player.isOnline()) player.getPersistentDataContainer().remove(legacyKey);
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
