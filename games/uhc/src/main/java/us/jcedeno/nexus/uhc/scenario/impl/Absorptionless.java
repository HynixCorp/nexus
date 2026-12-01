package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.potion.PotionEffectType;

/** Absorption hearts are disabled. */
final class Absorptionless extends Rule {
    Absorptionless() {
        super("absorptionless", "Absorptionless", Material.GOLDEN_APPLE, "Absorption hearts are disabled.");
    }

    @Override void start() {
        repeat(20, () -> online(player -> {
            if (player.hasPotionEffect(PotionEffectType.ABSORPTION)) player.removePotionEffect(PotionEffectType.ABSORPTION);
            if (player.getAbsorptionAmount() > 0) player.setAbsorptionAmount(0);
        }));
    }

    @EventHandler(ignoreCancelled = true)
    public void absorption(EntityPotionEffectEvent event) {
        if (event.getEntity() instanceof Player player && playing(player) && event.getNewEffect() != null
                && event.getModifiedType().equals(PotionEffectType.ABSORPTION)) event.setCancelled(true);
    }
}
