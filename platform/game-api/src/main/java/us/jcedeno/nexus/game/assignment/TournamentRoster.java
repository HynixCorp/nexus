package us.jcedeno.nexus.game.assignment;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.team.TeamService;

/** Exact teams installed on a private tournament allocation by the control plane. */
public final class TournamentRoster {
    private final String arena;
    private final List<List<UUID>> teams;
    private final Set<UUID> confirmed = new HashSet<>();

    /** Parses the private allocation's trusted settings. */
    public TournamentRoster(ServerContext context) {
        arena = context == null ? "" : context.setting("tournament.arena").orElse("");
        if (arena.isEmpty()) {
            teams = List.of();
            return;
        }
        if (!arena.equals(context.serverId())) throw new IllegalArgumentException("Invalid tournament arena identity");
        teams = List.of(team(context, "tournament.first"), team(context, "tournament.second"));
        var members = new HashSet<>(teams.getFirst());
        members.addAll(teams.getLast());
        if (teams.getFirst().size() != teams.getLast().size() || members.size() != 2 * teams.getFirst().size()) {
            throw new IllegalArgumentException("Invalid tournament team roster");
        }
    }

    private static List<UUID> team(ServerContext context, String key) {
        return List.of(context.setting(key).orElseThrow().split(",")).stream().map(UUID::fromString).toList();
    }

    /** Whether this backend belongs to a tournament. */
    public boolean configured() { return !teams.isEmpty(); }

    /** An ordinary game accepts everyone under its existing admission rules. */
    public boolean plays(UUID player) { return !configured() || teams.stream().anyMatch(team -> team.contains(player)); }

    /** Accepts a member only when the trusted Velocity delivery matches its full side. */
    public boolean confirm(Arrival arrival) {
        if (!configured()) return true;
        for (int i = 0; i < teams.size(); i++) {
            var side = teams.get(i);
            if (arrival.ticketId().equals(arena + "-" + (i + 1)) && side.equals(arrival.party())
                    && side.contains(arrival.recipient())) {
                confirmed.add(arrival.recipient());
                return true;
            }
        }
        return false;
    }

    /** A reconnect needs a new assignment for its new backend connection. */
    public void disconnected(UUID player) { confirmed.remove(player); }

    /** Whether every assigned competitor is connected and has confirmed its side. */
    public boolean ready() {
        return !configured() || teams.stream().flatMap(List::stream).allMatch(id ->
            confirmed.contains(id) && Bukkit.getPlayer(id) != null);
    }

    /** Applies the exact sides to a game immediately before it plans or starts play. */
    public void assign(TeamService service) {
        if (!configured()) return;
        teams.forEach(side -> side.forEach(service::leave));
        for (var side : teams) {
            var team = service.create(side.getFirst());
            for (UUID member : side) service.join(team, member);
        }
    }
}
