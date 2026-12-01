package us.jcedeno.nexus.game;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.*;

/** Mutable state is confined to the server thread. */
final class SessionPlayer implements Participant {
    private final UUID uuid;
    private final String name;
    private final TeamService teams;
    final Map<String, Long> stats = new HashMap<>();
    State state;
    long deadline;
    double damage;

    SessionPlayer(Player player, TeamService teams, State state) {
        uuid = player.getUniqueId();
        name = player.getName();
        this.teams = teams;
        this.state = state;
    }

    public UUID uuid() { return uuid; }
    public String name() { return name; }
    public State state() { return state; }
    public Optional<Player> player() { return Optional.ofNullable(Bukkit.getPlayer(uuid)); }
    public Optional<Team> team() { return teams.teamOf(uuid); }
    public long stat(String key) { return stats.getOrDefault(key, 0L); }
    public int kills() { return Math.toIntExact(stats.getOrDefault("kills", 0L)); }
}
