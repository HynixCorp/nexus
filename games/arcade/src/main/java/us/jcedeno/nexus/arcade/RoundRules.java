package us.jcedeno.nexus.arcade;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.ToIntFunction;

/** Small shared rules used by elimination, infection and scoring games. */
final class RoundRules {
    private RoundRules() {}

    static List<UUID> best(Collection<UUID> candidates, ToIntFunction<UUID> score) {
        int top = candidates.stream().mapToInt(score).max().orElse(Integer.MIN_VALUE);
        return candidates.stream().filter(id -> score.applyAsInt(id) == top).toList();
    }

    static int accelerate(int base, int floor, int reduction, int rounds) {
        return Math.max(floor, base - reduction * rounds);
    }

    static int minoritySize(int players, int ratio) {
        return Math.min(players - 1, Math.max(1, players / ratio));
    }

    static int leadingSide(int first, int second, int limit, boolean timedOut, boolean firstPresent, boolean secondPresent) {
        if (!firstPresent || !secondPresent) {
            return firstPresent ? 0 : secondPresent ? 1 : -1;
        }
        if (timedOut || Math.max(first, second) >= limit) {
            return first == second ? -1 : first > second ? 0 : 1;
        }
        return -2;
    }
}
