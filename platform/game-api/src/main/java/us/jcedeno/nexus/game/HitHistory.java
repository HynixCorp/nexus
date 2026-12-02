package us.jcedeno.nexus.game;

import java.util.*;

/** Match-local combat history. Expired attackers and previous lives cannot earn credit. */
public final class HitHistory {
    private final long window;
    private final Map<UUID, LinkedHashMap<UUID, Long>> hits = new HashMap<>();

    /** Creates a history with the given maximum age for hit credit, in ticks. */
    public HitHistory(long windowTicks) { window = windowTicks; }

    /** Records a hit, moving the attacker to the front of the credit order. */
    public void record(UUID victim, UUID attacker, long tick) {
        if (victim.equals(attacker)) return;
        var attackers = hits.computeIfAbsent(victim, ignored -> new LinkedHashMap<>());
        attackers.values().removeIf(t -> tick - t > window);
        attackers.putLast(attacker, tick);
    }

    /** Clears the victim's history and returns eligible attackers, most recent first. */
    public List<UUID> consume(UUID victim, long tick) {
        var attackers = hits.remove(victim);
        if (attackers == null) return List.of();
        return attackers.reversed().entrySet().stream().filter(e -> tick - e.getValue() <= window)
            .map(Map.Entry::getKey).toList();
    }
}
