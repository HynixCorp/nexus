package us.jcedeno.nexus.game.team;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Team management: fixed size from mode (solo = 1), manual invites/joins before start, random fill +
 * balancing at start, friendly fire toggle, team chat, scoreboard team colors/prefixes.
 */
public interface TeamService {
    int teamSize();
    Collection<Team> teams();
    Optional<Team> teamOf(UUID player);
    Team create(UUID leader);
    boolean join(Team team, UUID player);
    void leave(UUID player);
    /** Put every team-less participant into a team and balance sizes. */
    void autoAssign();
    boolean friendlyFire();
    void friendlyFire(boolean enabled);
}
