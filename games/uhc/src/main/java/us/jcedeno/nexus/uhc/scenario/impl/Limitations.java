package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;

/** Each player can harvest a limited number of iron, gold and diamond ore blocks. */
final class Limitations extends Rule {
    Limitations() {
        super("limitations", "Limitations", Material.RAW_GOLD, "Each player can harvest a limited number of iron, gold and diamond ore blocks.");
    }

    private final Map<UUID, Map<String, Integer>> harvested = new HashMap<>();

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void cap(BlockDropItemEvent event) {
        if (!playing(event.getPlayer()) || event.getItems().isEmpty()) return;
        Material type = event.getBlockState().getType();
        String key;
        int fallback;
        if (Tag.DIAMOND_ORES.isTagged(type)) { key = "diamond"; fallback = 16; }
        else if (Tag.GOLD_ORES.isTagged(type)) { key = "gold"; fallback = 32; }
        else if (Tag.IRON_ORES.isTagged(type)) { key = "iron"; fallback = 64; }
        else return;
        var used = harvested.computeIfAbsent(event.getPlayer().getUniqueId(), ignored -> new HashMap<>());
        int count = used.getOrDefault(key, 0);
        if (Harvest.allowed(count, integer(key, fallback, 0, 4096), 1) == 0) {
            event.getItems().clear();
        } else {
            used.put(key, count + 1);
        }
    }

    @Override void stop() { harvested.clear(); }
}
