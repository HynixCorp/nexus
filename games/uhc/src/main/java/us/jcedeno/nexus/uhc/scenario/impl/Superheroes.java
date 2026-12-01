package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffectType;

/** Each player receives one randomly assigned superpower. */
final class Superheroes extends PlayerBonuses {
    Superheroes() {
        super("superheroes", "Superheroes", Material.BEACON, "Each player receives one randomly assigned superpower.", "kings");
    }

    private final Map<UUID, PotionEffectType> powers = new HashMap<>();

    @Override void refresh(Player player) {
        PotionEffectType power = powers.computeIfAbsent(player.getUniqueId(), ignored -> {
            var choices = List.of(PotionEffectType.STRENGTH, PotionEffectType.SPEED, PotionEffectType.RESISTANCE,
                    PotionEffectType.HASTE, PotionEffectType.JUMP_BOOST, PotionEffectType.FIRE_RESISTANCE);
            return choices.get(ThreadLocalRandom.current().nextInt(choices.size()));
        });
        effect(player, power, integer("level", 1, 1, 3) - 1, 60);
    }

    @Override void stop() { super.stop(); powers.clear(); }
}
