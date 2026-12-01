package us.jcedeno.nexus.meetup;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** A surviving side wins as a roster, including members eliminated earlier in the round. */
final class Victory {
    private Victory() {}

    static <P, S> Optional<List<P>> decide(List<P> roster, List<P> remaining, Function<P, S> side) {
        if (remaining.isEmpty()) return Optional.of(List.of());
        S survivor = side.apply(remaining.getFirst());
        if (remaining.stream().anyMatch(player -> !survivor.equals(side.apply(player)))) {
            return Optional.empty();
        }
        return Optional.of(roster.stream().filter(player -> survivor.equals(side.apply(player))).toList());
    }

    /** Distributes shuffled entrants evenly across at least two sides. */
    static <P> List<List<P>> group(List<P> shuffled, int capacity) {
        int count = Math.max(2, Math.ceilDiv(shuffled.size(), capacity));
        List<List<P>> groups = new ArrayList<>();
        for (int i = 0; i < count; i++) groups.add(new ArrayList<>());
        for (int i = 0; i < shuffled.size(); i++) groups.get(i % count).add(shuffled.get(i));
        return groups.stream().filter(group -> !group.isEmpty()).map(List::copyOf).toList();
    }
}
