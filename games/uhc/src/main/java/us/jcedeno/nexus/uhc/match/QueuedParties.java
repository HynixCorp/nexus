package us.jcedeno.nexus.uhc.match;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.team.TeamService;

/** Admitted matchmaking recipients grouped by ticket until the roster locks. */
final class QueuedParties {
    private final Map<UUID, Arrival> arrivals = new LinkedHashMap<>();

    void arrive(Arrival arrival) { arrivals.put(arrival.recipient(), arrival); }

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

    void assign(TeamService teams, Collection<UUID> roster, boolean fixedTeams) {
        var groups = groups(roster, teams.teamSize());
        groups.forEach(group -> group.forEach(teams::leave));
        for (var group : groups) {
            if (fixedTeams) {
                teams.teams().stream().filter(team -> team.members().size() + group.size() <= teams.teamSize())
                    .min(java.util.Comparator.comparingInt(team -> team.members().size()))
                    .ifPresent(team -> group.forEach(player -> teams.join(team, player)));
            } else {
                var team = teams.create(group.getFirst());
                group.forEach(player -> teams.join(team, player));
            }
        }
    }
}
