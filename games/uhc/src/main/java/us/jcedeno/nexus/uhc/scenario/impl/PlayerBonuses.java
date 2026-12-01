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
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;

/** Owns transient max-health modifiers and renewable potion effects for living participants. */
abstract class PlayerBonuses extends Rule {
    private final Map<UUID, Map<PotionEffectType, PotionEffect>> applied = new HashMap<>();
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
        if (!player.isDead()) player.setHealth(Math.clamp(player.getHealth() + Math.max(0, bonus - old), 1, attribute.getValue()));
    }

    void effect(Player player, PotionEffectType type, int amplifier, int duration) {
        // The match can disable strength potions. Apply a power's attack bonus independently.
        if (type.equals(PotionEffectType.STRENGTH)) {
            var attack = player.getAttribute(Attribute.ATTACK_DAMAGE);
            if (attack != null && attack.getModifier(key) == null) {
                attack.addTransientModifier(new AttributeModifier(key, 3.0 * (amplifier + 1), AttributeModifier.Operation.ADD_NUMBER));
            }
            return;
        }
        PotionEffect current = player.getPotionEffect(type);
        if (current != null && (current.getAmplifier() > amplifier || (current.getAmplifier() == amplifier
                && (current.isInfinite() || current.getDuration() > duration)))) return;
        PotionEffect effect = new PotionEffect(type, duration, amplifier, true, false, false);
        if (player.addPotionEffect(effect)) {
            applied.computeIfAbsent(player.getUniqueId(), ignored -> new HashMap<>()).put(type, effect);
        }
    }

    @EventHandler public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() == context.session()) event.participant().player().ifPresent(this::remove);
    }

    @EventHandler public void ready(UhcPlayerReadyEvent event) {
        if (event.match() == context && playing(event.player())) refresh(event.player());
    }

    void clearLeadership(Player player) {
        var attack = player.getAttribute(Attribute.ATTACK_DAMAGE);
        if (attack != null && attack.getModifier(key) != null) attack.removeModifier(key);
        health(player, 0);
        removeEffect(player, PotionEffectType.RESISTANCE);
        removeEffect(player, PotionEffectType.HASTE);
    }

    private void remove(Player player) {
        clearLeadership(player);
        var effects = applied.get(player.getUniqueId());
        if (effects != null) java.util.List.copyOf(effects.keySet()).forEach(type -> removeEffect(player, type));
        applied.remove(player.getUniqueId());
    }

    private void removeEffect(Player player, PotionEffectType type) {
        var effects = applied.get(player.getUniqueId());
        PotionEffect own = effects == null ? null : effects.remove(type);
        var current = player.getPotionEffect(type);
        if (own != null && current != null && current.getAmplifier() == own.getAmplifier() && current.isAmbient()
                && !current.hasParticles() && !current.hasIcon() && !current.isInfinite()
                && current.getDuration() <= own.getDuration()) player.removePotionEffect(type);
    }

    @EventHandler
    public void movedWorld(PlayerChangedWorldEvent event) {
        if (inMatch(event.getFrom()) && !context.matchWorld(event.getPlayer().getWorld())) remove(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST) public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (inMatch(player.getWorld())) remove(player);
    }

    @Override void stop() {
        Bukkit.getOnlinePlayers().forEach(this::remove);
        applied.clear();
    }
}
