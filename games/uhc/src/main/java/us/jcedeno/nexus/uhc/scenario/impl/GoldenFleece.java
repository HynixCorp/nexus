package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Material;
import org.bukkit.entity.Sheep;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;

/** Sheep killed by players can drop iron, gold or a diamond. */
final class GoldenFleece extends Rule {
    GoldenFleece() {
        super("goldenfleece", "GoldenFleece", Material.WHITE_WOOL, "Sheep killed by players can drop iron, gold or a diamond.");
    }

    @EventHandler(ignoreCancelled = true)
    public void fleece(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Sheep) || !inMatch(event.getEntity().getWorld()) || !playing(event.getEntity().getKiller())
                || ThreadLocalRandom.current().nextDouble() >= number("chance", 0.25, 0, 1)) return;
        Material reward = switch (ThreadLocalRandom.current().nextInt(3)) {
            case 0 -> Material.IRON_INGOT;
            case 1 -> Material.GOLD_INGOT;
            default -> Material.DIAMOND;
        };
        event.getDrops().add(new ItemStack(reward));
    }
}
