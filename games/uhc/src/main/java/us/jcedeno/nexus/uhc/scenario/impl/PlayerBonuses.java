package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/** Owns transient max-health modifiers and renewable potion effects for living participants. */
abstract class PlayerBonuses extends Rule {
    private final Map<UUID, Map<PotionEffectType, PotionEffect>> applied = new HashMap<>();
    private record Suspended(double bonus, double clippedHealth) {}
    private final Map<UUID, Suspended> suspended = new HashMap<>();
    private NamespacedKey key;
    PlayerBonuses(String id, String name, Material icon, String summary, String... conflicts) {
        super(id, name, icon, summary, conflicts);
    }

    @Override void start() {
        key = new NamespacedKey(context.plugin(), id());
        repeat(20, () -> online(this::refresh));
    }

    abstract void refresh(Player player);

    void health(Player player, double bonus) {
        var attribute = player.getAttribute(Attribute.MAX_HEALTH);
        if (attribute == null) return;
        var previous = attribute.getModifier(key);
        double old = previous == null ? 0 : previous.getAmount();
        if (Double.compare(old, bonus) == 0) return;
        if (previous != null) attribute.removeModifier(key);
        if (bonus > 0) attribute.addTransientModifier(new AttributeModifier(key, bonus, AttributeModifier.Operation.ADD_NUMBER));
        var returning = suspended.remove(player.getUniqueId());
        double increase = returning == null ? bonus - old
                : returning.clippedHealth() + Math.max(0, bonus - returning.bonus());
        if (!player.isDead()) player.setHealth(Math.clamp(player.getHealth() + increase, 1, attribute.getValue()));
    }

    void effect(Player player, PotionEffectType type, int amplifier, int duration) {
        PotionEffect current = player.getPotionEffect(type);
        if (current != null && (current.getAmplifier() > amplifier || (current.getAmplifier() == amplifier
                && (current.isInfinite() || current.getDuration() > duration)))) return;
        PotionEffect effect = new PotionEffect(type, duration, amplifier, true, false, false);
        if (player.addPotionEffect(effect)) {
            applied.computeIfAbsent(player.getUniqueId(), ignored -> new HashMap<>()).put(type, effect);
        }
    }

    private void remove(Player player) {
        var attribute = player.getAttribute(Attribute.MAX_HEALTH);
        if (attribute != null && attribute.getModifier(key) != null) {
            attribute.removeModifier(key);
            if (player.getHealth() > attribute.getValue()) player.setHealth(attribute.getValue());
        }
        var effects = applied.remove(player.getUniqueId());
        if (effects == null) return;
        effects.forEach((type, own) -> {
            var current = player.getPotionEffect(type);
            if (current != null && current.getAmplifier() == own.getAmplifier() && current.isAmbient()
                    && !current.hasParticles() && !current.hasIcon() && !current.isInfinite()
                    && current.getDuration() <= own.getDuration()) player.removePotionEffect(type);
        });
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        var attribute = player.getAttribute(Attribute.MAX_HEALTH);
        var modifier = attribute == null ? null : attribute.getModifier(key);
        double before = player.getHealth();
        remove(player);
        if (modifier != null) {
            suspended.put(player.getUniqueId(), new Suspended(modifier.getAmount(), before - player.getHealth()));
        }
    }

    @Override void stop() {
        Bukkit.getOnlinePlayers().forEach(this::remove);
        applied.clear();
        suspended.clear();
    }
}
