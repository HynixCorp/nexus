package us.jcedeno.nexus.kitpvp;

import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;

final class KitLayouts {
    static final String DEFAULT = "012345678";
    private final Plugin plugin;
    private final boolean standalone;
    private final Map<String, PaperPreferences.Watch> watches = new HashMap<>();

    KitLayouts(Plugin plugin, boolean standalone, Set<String> ids) {
        this.plugin = plugin;
        this.standalone = standalone;
        var preferences = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        if (preferences != null && !standalone) {
            for (String id : ids) {
                watches.put(id, preferences.watch(plugin, "kitpvp.kit." + id, (player, state) -> {}, (player, error) -> {}));
            }
        }
    }

    static boolean valid(String value) {
        return value != null && value.length() == 9 && DEFAULT.chars().allMatch(digit -> value.indexOf(digit) >= 0);
    }

    String current(Player player, String kit) {
        var watch = watches.get(kit);
        String value;
        if (standalone) {
            value = player.getPersistentDataContainer().get(localKey(kit), PersistentDataType.STRING);
        } else if (watch != null) {
            value = watch.snapshot(player).flatMap(state -> state.getDocumentsList().stream()
                .filter(doc -> doc.getSlot() == 0).findFirst()).map(doc -> doc.getData().toStringUtf8()).orElse(null);
        } else {
            value = null;
        }
        return valid(value) ? value : DEFAULT;
    }

    CompletableFuture<?> save(Player player, String kit, String value) {
        if (!valid(value)) throw new IllegalArgumentException("Invalid hotbar order");
        if (standalone) {
            player.getPersistentDataContainer().set(localKey(kit), PersistentDataType.STRING, value);
            return CompletableFuture.completedFuture(null);
        }
        var watch = watches.get(kit);
        if (watch == null) return CompletableFuture.failedFuture(new IllegalStateException("Preferences unavailable"));
        return watch.save(player, 0, ByteString.copyFrom(value, StandardCharsets.UTF_8));
    }

    void apply(Player player, String kit) {
        PlayerInventory inventory = player.getInventory();
        String order = current(player, kit);
        var items = inventory.getStorageContents();
        for (int slot = 0; slot < 9; slot++) inventory.setItem(slot, items[order.charAt(slot) - '0']);
    }

    private NamespacedKey localKey(String kit) { return new NamespacedKey(plugin, "layout_" + kit); }
}
