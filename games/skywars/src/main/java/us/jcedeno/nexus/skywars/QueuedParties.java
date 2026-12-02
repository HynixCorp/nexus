package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;

/** Admitted matchmaking recipients grouped by ticket until the roster locks. */
final class QueuedParties {
    private final Map<UUID, Arrival> arrivals = new LinkedHashMap<>();

    boolean arrive(Arrival arrival) {
        var previous = arrivals.put(arrival.recipient(), arrival);
        return previous == null || !previous.ticketId().equals(arrival.ticketId());
    }

    void leave(UUID player) { arrivals.remove(player); }

    List<List<UUID>> groups(Collection<UUID> roster, int limit) {
        Map<String, List<UUID>> groups = new LinkedHashMap<>();
        for (UUID id : roster) {
            var arrival = arrivals.get(id);
            if (arrival == null || arrival.party().size() <= 1 || arrival.party().size() > limit) continue;
            groups.computeIfAbsent(arrival.ticketId(), ignored -> new ArrayList<>()).add(id);
        }
        return groups.values().stream().filter(group -> group.size() > 1 && group.size() <= limit)
            .map(List::copyOf).toList();
    }

    boolean hasOpponents(Collection<UUID> roster, int limit) {
        return groups(roster, limit).stream().noneMatch(group -> group.size() == roster.size());
    }

}
