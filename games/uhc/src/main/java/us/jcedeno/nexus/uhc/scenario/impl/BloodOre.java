package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;

/** Charges health for each harvested ore block, including blocks mined with VeinMiner. */
abstract class BloodOre extends Rule {
    private final Tag<Material> ores;
    BloodOre(String id, String name, Material icon, String summary, Tag<Material> ores, String... conflicts) {
        super(id, name, icon, summary, conflicts);
        this.ores = ores;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (playing(player) && ores.isTagged(event.getBlock().getType())) {
            player.setHealth(Math.max(0, player.getHealth() - number("health-cost", 1, 0, 20)));
        }
    }
}
