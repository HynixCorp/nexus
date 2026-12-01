package us.jcedeno.nexus.game.loot;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.random.RandomGenerator;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.event.ChestRefillEvent;
import us.jcedeno.nexus.game.world.*;

/** Region-scoped chest stocking. Register as a phase listener or call register/close for match lifetime. */
public final class ChestFiller implements Listener, AutoCloseable {
    private final Plugin plugin;
    private final Cuboid region;
    private final LootTable loot;
    private final RandomGenerator random;
    private final Set<Location> opened = new HashSet<>();
    private boolean busy, closed;
    public ChestFiller(Plugin plugin, Cuboid region, LootTable loot, RandomGenerator random) {
        this.plugin = plugin;
        this.region = region;
        this.loot = loot;
        this.random = random;
    }

    public void register() { Bukkit.getPluginManager().registerEvents(this, plugin); }
    public void close() { closed = true; HandlerList.unregisterAll(this); opened.clear(); }
    public boolean wasOpened(Location location) { return opened.contains(location.toBlockLocation()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) { markOpened(event.getInventory().getHolder(false)); }

    private void markOpened(InventoryHolder holder) {
        if (holder instanceof DoubleChest pair) {
            markOpened(pair.getLeftSide());
            markOpened(pair.getRightSide());
        } else if (holder instanceof Chest chest && region.contains(chest.getLocation())) opened.add(chest.getLocation());
    }

    /** Clears and stocks each eligible chest half independently. A null tier chooses by tier weight. */
    public CompletableFuture<Integer> refill(String tier, boolean openedOnly, int chunksPerTick) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("refill requires server thread");
        if (closed || busy) throw new IllegalStateException("chest filler is closed or busy");
        if (chunksPerTick < 1 || chunksPerTick > 256) throw new IllegalArgumentException("chunksPerTick outside 1..256");
        busy = true;
        int[] count = {0};
        return ChunkPreloader.visit(plugin, region, chunksPerTick, chunk -> {
            if (closed) throw new java.util.concurrent.CancellationException();
            for (var block : chunk.getTileEntities(false)) {
                if (!(block instanceof Chest chest) || !region.contains(chest.getLocation())) continue;
                if (openedOnly && !opened.contains(chest.getLocation())) continue;
                var items = tier == null ? loot.roll(random) : loot.roll(tier, random);
                var inventory = chest.getBlockInventory();
                var slots = new ArrayList<Integer>(inventory.getSize());
                for (int i = 0; i < inventory.getSize(); i++) slots.add(i);
                Collections.shuffle(slots, random);
                inventory.clear();
                for (int i = 0; i < Math.min(slots.size(), items.size()); i++) inventory.setItem(slots.get(i), items.get(i));
                opened.remove(chest.getLocation());
                count[0]++;
            }
        }).thenApply(ignored -> {
            new ChestRefillEvent(region, count[0]).callEvent();
            return count[0];
        }).whenComplete((value, error) -> busy = false);
    }
}
