package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Accumulates placement and bonus points across the rotation. Equal results share competition rank. */
final class PartyScores {
    record Placement(UUID player, int rank, int points) {}

    private final List<Integer> awards;
    private final Map<UUID, Integer> totals = new LinkedHashMap<>();

    PartyScores(Collection<UUID> entrants, List<Integer> awards) {
        this.awards = List.copyOf(awards);
        entrants.forEach(id -> totals.put(id, 0));
    }

    Map<UUID, Integer> add(Set<UUID> winners, Map<UUID, Integer> performance, Map<UUID, Integer> bonus) {
        var entries = new ArrayList<>(performance.keySet());
        entries.removeIf(id -> !totals.containsKey(id));
        entries.sort(Comparator.<UUID, Boolean>comparing(winners::contains).reversed()
            .thenComparing(Comparator.comparingInt((UUID id) -> winners.contains(id) ? 0 : performance.get(id)).reversed()));
        var earned = new LinkedHashMap<UUID, Integer>();
        int rank = 0;
        UUID previous = null;
        for (int i = 0; i < entries.size(); i++) {
            UUID id = entries.get(i);
            if (previous == null || winners.contains(previous) != winners.contains(id)
                || (!winners.contains(id) && !performance.get(previous).equals(performance.get(id)))) {
                rank = i + 1;
            }
            int placement = !winners.isEmpty() && rank <= awards.size() ? awards.get(rank - 1) : 0;
            int points = placement + bonus.getOrDefault(id, 0);
            totals.merge(id, points, Integer::sum);
            earned.put(id, points);
            previous = id;
        }
        return earned;
    }

    int points(UUID player) {
        return totals.getOrDefault(player, 0);
    }

    List<Placement> podium(Collection<UUID> eligible) {
        var order = totals.keySet().stream().filter(eligible::contains)
            .sorted(Comparator.comparingInt(this::points).reversed()).toList();
        var result = new ArrayList<Placement>();
        int previous = -1;
        int rank = 0;
        for (int i = 0; i < order.size(); i++) {
            UUID id = order.get(i);
            int points = points(id);
            if (points != previous) {
                rank = i + 1;
            }
            if (points == 0 || rank > 3) {
                break;
            }
            result.add(new Placement(id, rank, points));
            previous = points;
        }
        return List.copyOf(result);
    }
}
