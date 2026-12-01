package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.function.Predicate;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;

/** Charges health for each harvested ore block, including blocks mined with VeinMiner. */
abstract class BloodOre extends Rule {
    private final Predicate<Material> ores;
    BloodOre(String id, String name, Material icon, String summary, Predicate<Material> ores, String... conflicts) {
        super(id, name, icon, summary, conflicts);
        this.ores = ores;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (playing(player) && ores.test(event.getBlock().getType())) {
            player.damage(number("health-cost", 1, 0, 20), DamageSource.builder(DamageType.GENERIC_KILL).build());
        }
    }
}
