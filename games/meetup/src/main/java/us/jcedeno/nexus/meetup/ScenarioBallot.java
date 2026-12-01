package us.jcedeno.nexus.meetup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

/** Samples a ballot without replacement and counts one changeable vote per active entrant. */
final class ScenarioBallot<T> {
    private final List<T> options;
    private final Map<UUID, T> votes = new HashMap<>();

    ScenarioBallot(List<T> pool, int count, RandomGenerator random) {
        List<T> shuffled = new ArrayList<>(pool.stream().distinct().toList());
        if (count < 1 || count > shuffled.size()) throw new IllegalArgumentException("Invalid ballot size");
        for (int i = 0; i < count; i++) {
            Collections.swap(shuffled, i, random.nextInt(i, shuffled.size()));
        }
        options = List.copyOf(shuffled.subList(0, count));
    }

    List<T> options() { return options; }
    T voteOf(UUID player) { return votes.get(player); }

    boolean vote(UUID player, T option) {
        if (!options.contains(option)) return false;
        votes.put(player, option);
        return true;
    }

    void remove(UUID player) { votes.remove(player); }

    long count(T option) {
        return votes.values().stream().filter(option::equals).count();
    }

    T winner(RandomGenerator random) {
        long highest = -1;
        List<T> tied = new ArrayList<>();
        for (T option : options) {
            long count = count(option);
            if (count > highest) {
                tied.clear();
                highest = count;
            }
            if (count == highest) tied.add(option);
        }
        return tied.get(random.nextInt(tied.size()));
    }
}
