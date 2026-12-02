package us.jcedeno.nexus.game;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.spectator.SpectatorService;
import us.jcedeno.nexus.game.team.TeamService;
import us.jcedeno.nexus.proto.v1.GameState;

/**
 * One match running on this server. Created by {@link GameBootstrap}; owns the phase state machine,
 * participants, teams and spectators, and keeps the platform informed (GameState, open slots,
 * match result, shutdown request) through nexus-core's {@code ServerStatus}.
 */
public interface GameSession {
    Plugin plugin();
    GameDefinition definition();
    /** Active queue mode ("solo", "duos", ...) resolved from server settings key "game.mode". */
    String mode();

    /** Effective participant capacity after applying server and game limits. */
    default int capacity() { return definition().maxPlayers(); }

    GameState state();
    Phase currentPhase();
    /** Exit the current phase and enter {@code next} (main thread only). */
    void transition(Phase next);
    /** Ticks since the current phase started (20/s). */
    long phaseTicks();

    Collection<Participant> participants();
    /** Entrants still in contention, including those within reconnect grace. */
    Collection<Participant> alive();
    Optional<Participant> participant(UUID uuid);
    /** Adds a joining player as participant (WAITING/STARTING) or spectator (IN_GAME). */
    Participant join(Player player);
    void eliminate(Participant participant, EliminationCause cause);

    /**
     * Records an accepted opponent knockback without adding damage dealt. Call only after applying
     * a zero-damage hit that the game has validated against its own combat rules.
     */
    default void recordKnockback(Player attacker, Player victim) {
        throw new UnsupportedOperationException("Knockback recording is unavailable in this session");
    }

    /** Ends a respawnable life and returns credited attackers newest first, without eliminating the participant. */
    default List<UUID> consumeHitHistory(UUID victim) {
        return List.of();
    }

    TeamService teams();
    /** Whether a private tournament allocation has confirmed every assigned competitor. */
    default boolean tournamentReady() { return true; }
    /** Positions the exact tournament sides before a game plans its map seats. */
    default void assignTournamentTeams() {}
    SpectatorService spectators();

    /**
     * Freeze winners and stats, submit the result, fire GameEndEvent once, and enter ENDING.
     * In framework sessions termination supersedes pending gameplay transitions, start, and enter.
     */
    void end(Collection<Participant> winners);
    /**
     * Ask the platform to recycle this server after {@code delay}. Framework sessions flush a
     * pending result up to the configured deadline before sending the first recycle request.
     */
    void recycle(Duration delay);

    /** Per-player stat delta accumulated into the MatchResult ("kills", "wins", "deaths", ...). */
    void stat(UUID player, String key, long delta);

    enum EliminationCause { KILLED, ENVIRONMENT, DISCONNECTED, DISQUALIFIED, FORFEIT }
}
