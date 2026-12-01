package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

/** After a kill, damage protection lasts until the killer attacks or the timer expires. */
final class NoClean extends Rule {
    NoClean() {
        super("noclean", "NoClean", Material.SHIELD, "After a kill, damage protection lasts until the killer attacks or the timer expires.");
    }

    private final Map<UUID, Long> deadlines = new HashMap<>();

    @EventHandler public void kill(ParticipantEliminatedEvent event) {
        if (event.session() != context.session() || !context.started()) return;
        event.killer().ifPresent(killer -> deadlines.put(killer.uuid(),
                context.elapsedSeconds() + integer("seconds", 20, 1, 300)));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protect(EntityDamageEvent event) {
        UUID target = damageTarget(event.getEntity());
        if (target == null) return;
        Long until = deadlines.get(target);
        if (until == null) return;
        if (Harvest.remaining(until, context.elapsedSeconds()) > 0) event.setCancelled(true);
        else deadlines.remove(target);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void attacked(EntityDamageEvent event) {
        UUID target = damageTarget(event.getEntity());
        if (target == null || event.getFinalDamage() <= 0) return;
        Player attacker = us.jcedeno.nexus.uhc.combat.MatchRules.attacker(event);
        if (playing(attacker) && !target.equals(attacker.getUniqueId())) deadlines.remove(attacker.getUniqueId());
    }

    @Override void stop() { deadlines.clear(); }
}
