package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.entity.Display;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

/** Death loot goes into marked chests until the floating countdown expires and they explode. */
final class Timebomb extends Rule {
    Timebomb() {
        super("timebomb", "Timebomb", Material.CHEST, "Death loot goes into marked chests until the floating countdown expires and they explode.", "bomberman");
    }

    private record Bomb(List<Block> chests, String token, TextDisplay label, long deadline) {}
    private final List<Bomb> bombs = new ArrayList<>();
    private final Set<Chunk> acquiredTickets = new HashSet<>();
    private NamespacedKey marker;

    @Override void start() {
        marker = new NamespacedKey(context.plugin(), "timebomb");
        repeat(20, this::tick);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!playing(event.getEntity()) || event.getKeepInventory() || event.getDrops().isEmpty()) return;
        Block center = event.getEntity().getLocation().getBlock();
        List<Block> chests = new ArrayList<>();
        String token = UUID.randomUUID().toString();
        // Work within one already-loaded chunk. Leave excess loot in the normal death drops.
        storeIfRoom(center, token, event.getDrops(), chests);
        for (int dy = 0; dy <= 2 && !event.getDrops().isEmpty(); dy++) {
            for (int dx = -1; dx <= 1 && !event.getDrops().isEmpty(); dx++) {
                for (int dz = -1; dz <= 1 && !event.getDrops().isEmpty(); dz++) {
                    int y = center.getY() + dy;
                    if (y < center.getWorld().getMinHeight() || y >= center.getWorld().getMaxHeight() - 1
                            || ((center.getX() + dx) >> 4) != (center.getX() >> 4)
                            || ((center.getZ() + dz) >> 4) != (center.getZ() >> 4)) continue;
                    Block block = center.getRelative(dx, dy, dz);
                    storeIfRoom(block, token, event.getDrops(), chests);
                }
            }
        }
        if (chests.isEmpty()) return;
        Chunk chunk = center.getChunk();
        if (chunk.addPluginChunkTicket(context.plugin())) acquiredTickets.add(chunk);
        int seconds = integer("seconds", 30, 1, 300);
        Location above = chests.getFirst().getLocation().add(0.5, 1.4, 0.5);
        TextDisplay label = center.getWorld().spawn(above, TextDisplay.class, display -> {
            display.setPersistent(false);
            display.setBillboard(Display.Billboard.CENTER);
            display.text(countdown(seconds));
        });
        bombs.add(new Bomb(chests, token, label, context.elapsedSeconds() + seconds));
    }

    private void storeIfRoom(Block block, String token, List<ItemStack> drops, List<Block> chests) {
        if (block.getY() < block.getWorld().getMinHeight() || block.getY() >= block.getWorld().getMaxHeight() - 1
                || !block.isEmpty() || !block.getRelative(0, 1, 0).isEmpty()) return;
        block.setType(Material.CHEST, false);
        Chest chest = (Chest) block.getState();
        chest.getPersistentDataContainer().set(marker, PersistentDataType.STRING, token);
        chest.update();
        transfer(drops, chest.getBlockInventory());
        chests.add(block);
    }

    static void transfer(List<ItemStack> drops, Inventory inventory) {
        var iterator = drops.listIterator();
        while (iterator.hasNext()) {
            var overflow = inventory.addItem(iterator.next().clone());
            if (overflow.isEmpty()) {
                iterator.remove();
            } else {
                iterator.set(overflow.get(0));
                return;
            }
        }
    }

    private Component countdown(long remaining) {
        return message("countdown-prefix", "<red>Timebomb ").append(Component.text(remaining + "s"));
    }

    private void tick() {
        for (Bomb bomb : List.copyOf(bombs)) {
            if (context == null) return;
            long remaining = Harvest.remaining(bomb.deadline(), context.elapsedSeconds());
            if (remaining > 0) {
                bomb.label().text(countdown(remaining));
                continue;
            }
            bombs.remove(bomb);
            Location center = bomb.chests().getFirst().getLocation().add(0.5, 0.5, 0.5);
            clear(bomb, false);
            releaseTicket(center.getChunk());
            center.getWorld().createExplosion(center, (float) number("power", 4, 0.5, 10), false, flag("damage-blocks", true));
        }
    }

    private void clear(Bomb bomb, boolean returnLoot) {
        bomb.label().remove();
        for (Block block : bomb.chests()) {
            if (!(block.getState() instanceof Chest chest)
                    || !bomb.token().equals(chest.getPersistentDataContainer().get(marker, PersistentDataType.STRING))) continue;
            var inventory = chest.getBlockInventory();
            if (returnLoot) {
                for (ItemStack stack : inventory.getContents()) {
                    if (stack != null) block.getWorld().dropItemNaturally(block.getLocation(), stack);
                }
            }
            inventory.clear();
            block.setType(Material.AIR);
        }
    }

    private void releaseTicket(Chunk chunk) {
        if (bombs.stream().noneMatch(bomb -> bomb.chests().getFirst().getChunk().equals(chunk)) && acquiredTickets.remove(chunk)) {
            chunk.removePluginChunkTicket(context.plugin());
        }
    }

    @Override void stop() {
        bombs.forEach(bomb -> clear(bomb, true));
        bombs.clear();
        acquiredTickets.forEach(chunk -> chunk.removePluginChunkTicket(context.plugin()));
        acquiredTickets.clear();
    }
}
