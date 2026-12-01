package us.jcedeno.nexus.skywars;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Tracks the last accepted opponent hit for a single life, including zero-damage projectiles. */
final class KillCredit {
    private record Hit(UUID attacker, long tick) {}

    private final long windowTicks;
    private final Map<UUID, Hit> hits = new HashMap<>();

    KillCredit(long windowTicks) {
        this.windowTicks = windowTicks;
    }

    void hit(UUID victim, UUID attacker, long tick) {
        if (!victim.equals(attacker)) {
            hits.put(victim, new Hit(attacker, tick));
        }
    }

    Optional<UUID> eliminate(UUID victim, long tick) {
        Hit lastHit = hits.remove(victim);
        return lastHit != null && tick - lastHit.tick <= windowTicks
            ? Optional.of(lastHit.attacker) : Optional.empty();
    }
}
