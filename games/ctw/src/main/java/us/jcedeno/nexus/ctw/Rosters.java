package us.jcedeno.nexus.ctw;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;

final class Rosters {
    private final Map<UUID, String> tickets = new HashMap<>();
    private final Map<UUID, Side> sides = new HashMap<>();

    void assigned(MatchAssignments.Arrival arrival) {
        if (!sides.isEmpty()) return;
        if (arrival.party().size() > 1) tickets.put(arrival.recipient(), arrival.ticketId());
        else tickets.remove(arrival.recipient());
    }

    void quit(UUID player) { tickets.remove(player); }
    Side side(UUID player) { return sides.get(player); }

    void draft(GameSession session) {
        session.assignTournamentTeams();
        var players = List.copyOf(session.alive());
        // Up to sixteen seats. Minimize separated premade pairs before balancing headcounts.
        var groups = new HashMap<Object, Integer>();
        for (int i = 0; i < players.size(); i++) {
            UUID id = players.get(i).uuid();
            Object group = tickets.get(id);
            if (group == null) group = session.teams().teamOf(id).orElse(null);
            if (group != null) groups.merge(group, 1 << i, (a, b) -> a | b);
        }
        int best = Integer.MAX_VALUE, chosen = 0;
        int limit = 1 << players.size();
        for (int west = 1; west < limit - 1; west += 2) {
            int left = Integer.bitCount(west), right = players.size() - left;
            if (Math.max(left, right) > session.teams().teamSize()) continue;
            int score = Math.abs(left - right);
            for (int group : groups.values()) {
                score += limit * Integer.bitCount(group & west) * Integer.bitCount(group & ~west);
            }
            if (score < best) { best = score; chosen = west; }
        }
        for (int i = 0; i < players.size(); i++)
            sides.put(players.get(i).uuid(), (chosen & (1 << i)) == 0 ? Side.EAST : Side.WEST);
    }

    void apply(GameSession session) {
        sides.keySet().forEach(session.teams()::leave);
        for (Side side : Side.values()) {
            var players = members(session, side);
            Team team = session.teams().create(players.getFirst().uuid());
            players.forEach(p -> session.teams().join(team, p.uuid()));
        }
        session.teams().friendlyFire(false);
    }

    List<Participant> members(GameSession session, Side side) {
        return session.participants().stream().filter(p -> side(p.uuid()) == side).toList();
    }
}
