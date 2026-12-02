package us.jcedeno.nexus.duels;

import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;

/** Stores a nine-slot permutation per player, kit and save slot. Items come from the current kit. */
interface HotbarLayouts {
    List<Integer> DEFAULT = List.of(0, 1, 2, 3, 4, 5, 6, 7, 8);

    default int selected(UUID player, String kit) { return 0; }

    default int writableSlots(Player player, String kit) { return 1; }

    default void select(Player player, String kit, int slot) {}

    default void quit(UUID player) {}

    List<Integer> order(UUID player, String kit, int slot);

    CompletableFuture<?> save(Player player, String kit, int slot, List<Integer> order);

    default List<Integer> order(UUID player, String kit) {
        return order(player, kit, selected(player, kit));
    }

    default ItemStack[] rearrange(UUID player, String kit, ItemStack[] original) {
        return arrange(order(player, kit), original);
    }

    static ItemStack[] arrange(List<Integer> order, ItemStack[] original) {
        var result = original.clone();
        for (int slot = 0; slot < 9; slot++) result[slot] = original[order.get(slot)];
        return result;
    }

    private static boolean valid(List<Integer> order) {
        return order.size() == DEFAULT.size() && Set.copyOf(order).containsAll(DEFAULT);
    }

    final class Memory implements HotbarLayouts {
        private record Key(UUID player, String kit, int slot) {}
        private final Map<Key, List<Integer>> orders = new HashMap<>();

        @Override public List<Integer> order(UUID player, String kit, int slot) {
            var order = edited(player, kit, slot);
            return order == null ? DEFAULT : order;
        }

        private List<Integer> edited(UUID player, String kit, int slot) {
            return orders.get(new Key(player, kit, slot));
        }

        private List<Integer> edit(UUID player, String kit, int slot, List<Integer> order) {
            if (!valid(order)) throw new IllegalArgumentException("Expected each hotbar index exactly once");
            var copy = List.copyOf(order);
            orders.put(new Key(player, kit, slot), copy);
            return copy;
        }

        @Override public CompletableFuture<?> save(Player player, String kit, int slot, List<Integer> order) {
            Objects.checkIndex(slot, 1);
            edit(player.getUniqueId(), kit, slot, order);
            return CompletableFuture.completedFuture(null);
        }

        private void forget(UUID player) {
            orders.keySet().removeIf(key -> key.player().equals(player));
        }
    }

    final class Network implements HotbarLayouts {
        private record Key(UUID player, String kit) {}

        private final Map<String, PaperPreferences.Watch> watches = new HashMap<>();
        private final Map<Key, ListPreferencesResponse> loaded = new HashMap<>();
        private final Map<Key, Integer> selected = new HashMap<>();
        private final Memory edits = new Memory();

        Network(Plugin plugin, PaperPreferences preferences, Collection<String> kits) {
            for (String kit : kits) {
                watches.put(kit, preferences.watch(plugin, "duels.kit." + kit, (player, state) -> {
                    var key = new Key(player.getUniqueId(), kit);
                    loaded.put(key, state);
                    if (selected.getOrDefault(key, 0) >= state.getWritableSlots()) selected.remove(key);
                }, (player, failure) -> {}));
            }
        }

        @Override public int selected(UUID player, String kit) {
            return selected.getOrDefault(new Key(player, kit), 0);
        }

        @Override public int writableSlots(Player player, String kit) {
            return watches.get(kit).snapshot(player).map(ListPreferencesResponse::getWritableSlots).orElse(0);
        }

        @Override public void select(Player player, String kit, int slot) {
            Objects.checkIndex(slot, writableSlots(player, kit));
            selected.put(new Key(player.getUniqueId(), kit), slot);
        }

        @Override public List<Integer> order(UUID player, String kit, int slot) {
            var local = edits.edited(player, kit, slot);
            if (local != null) return local;
            var state = loaded.get(new Key(player, kit));
            if (state == null) return DEFAULT;
            return state.getDocumentsList().stream().filter(doc -> doc.getSlot() == slot).findFirst()
                .map(doc -> decode(doc.getData())).orElse(DEFAULT);
        }

        @Override public CompletableFuture<?> save(Player player, String kit, int slot, List<Integer> order) {
            select(player, kit, slot);
            var edited = edits.edit(player.getUniqueId(), kit, slot, order);
            byte[] encoded = new byte[edited.size()];
            for (int index = 0; index < encoded.length; index++) encoded[index] = edited.get(index).byteValue();
            return watches.get(kit).save(player, slot, ByteString.copyFrom(encoded));
        }

        @Override public void quit(UUID player) {
            loaded.keySet().removeIf(key -> key.player().equals(player));
            selected.keySet().removeIf(key -> key.player().equals(player));
            edits.forget(player);
        }

        private static List<Integer> decode(ByteString data) {
            if (data.size() != DEFAULT.size()) return DEFAULT;
            var order = new ArrayList<Integer>(DEFAULT.size());
            for (byte slot : data) order.add((int) slot);
            return valid(order) ? List.copyOf(order) : DEFAULT;
        }
    }
}
