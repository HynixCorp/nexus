package us.jcedeno.nexus.game;

import java.util.*;

/** Match-local combat history. Expired attackers and previous lives cannot earn credit. */
final class HitHistory {
    private final long window;
    private final Map<UUID, LinkedHashMap<UUID, Long>> hits = new HashMap<>();

    HitHistory(long windowTicks) { window = windowTicks; }

    void record(UUID victim, UUID attacker, long tick) {
        if (victim.equals(attacker)) return;
        var attackers = hits.computeIfAbsent(victim, ignored -> new LinkedHashMap<>());
        attackers.values().removeIf(t -> tick - t > window);
        attackers.putLast(attacker, tick);
    }

    List<UUID> consume(UUID victim, long tick) {
        var attackers = hits.remove(victim);
        if (attackers == null) return List.of();
        return attackers.reversed().entrySet().stream().filter(e -> tick - e.getValue() <= window)
            .map(Map.Entry::getKey).toList();
    }
}
