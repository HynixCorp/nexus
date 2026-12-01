package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;

/** Suppresses the configured ore harvest even with Silk Touch or Fortune. */
abstract class MissingOre extends Rule {
    private final Tag<Material> ores;
    MissingOre(String id, String name, Material icon, String summary, Tag<Material> ores, String... conflicts) {
        super(id, name, icon, summary, conflicts);
        this.ores = ores;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        if (!playing(event.getPlayer()) || !ores.isTagged(event.getBlock().getType())) return;
        event.setDropItems(false);
        if (!flag("keep-xp", false)) event.setExpToDrop(0);
    }
}
