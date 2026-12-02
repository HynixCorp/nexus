package us.jcedeno.nexus.tntgames;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/** Owns carrier selection, transfer locks and the atomic snapshot of an expired round. */
final class TagRounds {
    private final TntSettings.Tag rules;
    private final Random random;
    private final Map<UUID, Long> carriers = new LinkedHashMap<>();
    private int number;
    private long deadline;

    TagRounds(TntSettings.Tag rules, long seed) {
        this.rules = rules;
        this.random = new Random(seed);
    }

    List<UUID> start(Collection<UUID> players, long tick) {
        if (players.size() < 2) throw new IllegalArgumentException("TNT Tag needs at least two players");
        var candidates = new ArrayList<>(players);
        Collections.shuffle(candidates, random);
        int count = Math.min(candidates.size() - 1, Math.ceilDiv(candidates.size(), rules.playersPerBomb()));
        carriers.clear();
        candidates.subList(0, count).forEach(player -> carriers.put(player, tick));
        number++;
        deadline = tick + rules.roundTicks();
        return List.copyOf(carriers.keySet());
    }

    int number() {
        return number;
    }

    long deadline() {
        return deadline;
    }

    boolean tagged(UUID player) {
        return carriers.containsKey(player);
    }

    boolean pass(UUID from, UUID to, long tick) {
        Long unlocked = carriers.get(from);
        if (unlocked == null || tick < unlocked || tick >= deadline || tagged(to)) return false;
        carriers.remove(from);
        carriers.put(to, tick + rules.tagLockTicks());
        return true;
    }

    void remove(UUID player) {
        carriers.remove(player);
    }

    /** Null while a round is live. An empty list means all carriers already left contention. */
    List<UUID> finishIfDue(long tick) {
        if (tick < deadline && !carriers.isEmpty()) return null;
        var expired = List.copyOf(carriers.keySet());
        carriers.clear();
        return expired;
    }
}
