package us.jcedeno.nexus.game.loot;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.inventory.Inventory;

/** Fills a chest on its first accepted open in each generation, without loading any chunks. */
public final class RefillOnOpen<K> {
    private final Map<K, Integer> filled = new HashMap<>();

    /** Replaces a chest's contents. The callback may use the location key and generation as seed inputs. */
    @FunctionalInterface
    public interface Filler<K> {
        void fill(K key, Inventory inventory, int generation);
    }

    /**
     * Runs the supplied filler if this chest needs stocking. Call on the server thread after
     * validating access. Failed fills can be retried on the next open.
     */
    public boolean fill(K key, Inventory inventory, int generation, Filler<K> filler) {
        if (Integer.valueOf(generation).equals(filled.get(key))) return false;
        filler.fill(key, inventory, generation);
        filled.put(key, generation);
        return true;
    }
}
