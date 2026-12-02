package us.jcedeno.nexus.defusal;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.participant.Participant;

final class DefusalRoster {
    private final Map<UUID, MatchAssignments.Arrival> arrivals = new HashMap<>();

    void assigned(MatchAssignments.Arrival arrival) { arrivals.put(arrival.recipient(), arrival); }
    void quit(UUID id) { arrivals.remove(id); }
    void clear() { arrivals.clear(); }

    Map<UUID, DefusalTeam> lock(GameSession game) {
        List<UUID> ids = game.alive().stream().sorted(java.util.Comparator.comparing(Participant::name))
            .map(Participant::uuid).toList();
        var previous = ids.stream().map(id -> game.teams().teamOf(id).orElse(null)).toList();
        int bestMask = 0;
        int bestCost = Integer.MAX_VALUE;
        // Ten seats keep this balanced partition search bounded even with overlapping premade groups.
        for (int mask = 1; mask < 1 << ids.size(); mask += 2) {
            if (Math.abs(ids.size() - 2 * Integer.bitCount(mask)) > 1) continue;
            int cost = 0;
            for (int i = 0; i < ids.size(); i++) {
                for (int j = i + 1; j < ids.size(); j++) {
                    if (ember(mask, i) == ember(mask, j)) continue;
                    if (matchedParty(ids.get(i), ids.get(j))) cost += 100;
                    if (previous.get(i) != null && previous.get(i) == previous.get(j)) cost++;
                }
            }
            if (cost < bestCost) {
                bestCost = cost;
                bestMask = mask;
            }
        }
        Map<UUID, DefusalTeam> seats = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) seats.put(ids.get(i), ember(bestMask, i) ? DefusalTeam.EMBER : DefusalTeam.TIDE);
        ids.forEach(game.teams()::leave);
        for (var side : DefusalTeam.values()) {
            var players = ids.stream().filter(id -> seats.get(id) == side).toList();
            var team = game.teams().create(players.getFirst());
            players.forEach(id -> game.teams().join(team, id));
        }
        game.teams().friendlyFire(false);
        clear();
        return seats;
    }

    private boolean matchedParty(UUID first, UUID second) {
        var one = arrivals.get(first);
        var two = arrivals.get(second);
        if (one != null && two != null && !one.ticketId().equals(two.ticketId())) return false;
        return one != null && one.party().contains(second) || two != null && two.party().contains(first);
    }

    private static boolean ember(int mask, int seat) { return (mask & (1 << seat)) != 0; }
}
