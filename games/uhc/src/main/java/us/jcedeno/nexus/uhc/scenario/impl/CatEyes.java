package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffectType;

/** Players have night vision. */
final class CatEyes extends PlayerBonuses {
    CatEyes() {
        super("cateyes", "CatEyes", Material.ENDER_EYE, "Players have night vision.");
    }

    @Override void refresh(Player player) { effect(player, PotionEffectType.NIGHT_VISION, 0, 240); }
}
