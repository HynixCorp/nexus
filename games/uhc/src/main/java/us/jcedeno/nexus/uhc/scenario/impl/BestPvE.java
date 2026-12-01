package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

/** Damage-free players earn extra hearts each interval. A kill restores eligibility. */
final class BestPvE extends PlayerBonuses {
    BestPvE() {
        super("bestpve", "BestPvE", Material.GLISTERING_MELON_SLICE, "Damage-free players earn extra hearts each interval. A kill restores eligibility.");
    }

    private final Set<UUID> disqualified = new HashSet<>();
    private final Map<UUID, Double> bonuses = new HashMap<>();
    private long nextReward = -1;

    @Override void start() {
        super.start();
        repeat(20, () -> {
            if (!context.started()) return;
            long now = context.elapsedSeconds();
            int interval = integer("interval-seconds", 600, 1, 7200);
            if (nextReward < 0) nextReward = now + interval;
            if (now < nextReward) return;
            nextReward = now + interval;
            online(player -> {
                UUID id = player.getUniqueId();
                if (!disqualified.contains(id)) {
                    bonuses.compute(id, (ignored, old) -> Math.min(number("max-extra-health", 40, 2, 200),
                            (old == null ? 0 : old) + number("health-per-interval", 2, 1, 20)));
                    refresh(player);
                }
            });
        });
    }

    @Override void refresh(Player player) { health(player, bonuses.getOrDefault(player.getUniqueId(), 0.0)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hit(EntityDamageEvent event) {
        UUID target = damageTarget(event.getEntity());
        if (target != null && event.getFinalDamage() > 0) disqualified.add(target);
    }

    @EventHandler public void kill(ParticipantEliminatedEvent event) {
        creditedKiller(event).ifPresent(killer -> disqualified.remove(killer.getUniqueId()));
    }

    @Override public Map<String, String> snapshot() {
        var state = new HashMap<String, String>();
        state.put("next", Long.toString(nextReward));
        bonuses.forEach((id, bonus) -> state.put("bonus/" + id, bonus.toString()));
        disqualified.forEach(id -> state.put("dq/" + id, "true"));
        return state;
    }

    @Override public void restore(Map<String, String> state) {
        nextReward = Long.parseLong(state.get("next"));
        state.forEach((key, value) -> {
            if (key.startsWith("bonus/")) bonuses.put(UUID.fromString(key.substring(6)), Double.parseDouble(value));
            if (key.startsWith("dq/")) disqualified.add(UUID.fromString(key.substring(3)));
        });
    }

    @Override void stop() {
        super.stop();
        disqualified.clear();
        bonuses.clear();
        nextReward = -1;
    }
}
