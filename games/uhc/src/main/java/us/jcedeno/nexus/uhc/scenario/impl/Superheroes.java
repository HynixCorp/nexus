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

    @Override public Map<String, String> snapshot() {
        var state = new HashMap<String, String>();
        powers.forEach((uuid, power) -> state.put(uuid.toString(), org.bukkit.Registry.MOB_EFFECT.getKeyOrThrow(power).toString()));
        return state;
    }

    @Override public void restore(Map<String, String> state) {
        state.forEach((uuid, power) -> powers.put(UUID.fromString(uuid),
                org.bukkit.Registry.MOB_EFFECT.getOrThrow(org.bukkit.NamespacedKey.fromString(power))));
    }

    @Override void stop() { super.stop(); powers.clear(); }
}
