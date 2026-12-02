package us.jcedeno.nexus.cosmetics;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;

interface OwnershipProvider extends AutoCloseable {
    record Snapshot(Set<String> owned, Map<String, String> equipped, EconomyEntitlements entitlements) {
        public Snapshot {
            owned = Set.copyOf(owned);
            equipped = Map.copyOf(equipped);
        }

        Catalog.Item equipped(Catalog catalog, Catalog.Slot slot) {
            String id = equipped.get(slot.id());
            if (id == null || !owned.contains(id)) return null;
            var item = catalog.find(id);
            return item != null && item.slot() == slot ? item : null;
        }
    }

    CompletableFuture<Snapshot> read(UUID player);

    CompletableFuture<Void> change(UUID player, Catalog.Item item, boolean equip);

    @Override
    default void close() {}

    final class Development implements OwnershipProvider {
        private final Set<String> owned;
        private final Map<UUID, Map<String, String>> selections = new ConcurrentHashMap<>();

        Development(Catalog catalog) {
            owned = catalog.ids();
        }

        @Override
        public CompletableFuture<Snapshot> read(UUID player) {
            return CompletableFuture.completedFuture(new Snapshot(owned, selections.getOrDefault(player, Map.of()),
                EconomyEntitlements.getDefaultInstance()));
        }

        @Override
        public CompletableFuture<Void> change(UUID player, Catalog.Item item, boolean equip) {
            selections.compute(player, (ignored, previous) -> {
                var next = new HashMap<>(previous == null ? Map.of() : previous);
                if (equip) next.put(item.slot().id(), item.id());
                else next.remove(item.slot().id(), item.id());
                return Map.copyOf(next);
            });
            return CompletableFuture.completedFuture(null);
        }
    }
}
