package us.jcedeno.nexus.meetup;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/** Draws weighted equipment combinations whose costs add up to the configured budget. */
final class KitRoller<T> {
    record Choice<T>(T value, int points, int weight) {
        Choice {
            if (points < 0 || weight < 1) throw new IllegalArgumentException("Invalid kit points or weight");
        }
    }

    private final List<List<Choice<T>>> groups;
    private final int budget;
    private final boolean[][] reachable;

    KitRoller(List<List<Choice<T>>> groups, int budget) {
        if (budget < 1 || budget > 256) throw new IllegalArgumentException("Kit budget must be 1..256");
        this.groups = groups.stream().map(List::copyOf).toList();
        this.budget = budget;
        reachable = new boolean[groups.size() + 1][budget + 1];
        reachable[groups.size()][0] = true;
        for (int i = groups.size() - 1; i >= 0; i--) {
            for (int points = 0; points <= budget; points++) {
                for (var option : this.groups.get(i)) {
                    if (option.points() <= points && reachable[i + 1][points - option.points()]) {
                        reachable[i][points] = true;
                        break;
                    }
                }
            }
        }
        if (!reachable[0][budget]) throw new IllegalArgumentException("Kit budget is unreachable");
    }

    List<Choice<T>> roll(RandomGenerator random) {
        int remaining = budget;
        List<Choice<T>> items = new ArrayList<>(groups.size());
        for (int i = 0; i < groups.size(); i++) {
            List<Choice<T>> viable = new ArrayList<>();
            long totalWeight = 0;
            for (var option : groups.get(i)) {
                if (option.points() <= remaining && reachable[i + 1][remaining - option.points()]) {
                    viable.add(option);
                    totalWeight += option.weight();
                }
            }
            long ticket = random.nextLong(totalWeight);
            for (var option : viable) {
                ticket -= option.weight();
                if (ticket < 0) {
                    items.add(option);
                    remaining -= option.points();
                    break;
                }
            }
        }
        return List.copyOf(items);
    }
}
