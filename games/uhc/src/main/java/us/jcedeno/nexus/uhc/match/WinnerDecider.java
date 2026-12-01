package us.jcedeno.nexus.uhc.match;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;

/** Winner selection shared by solos and teams, with disconnects still in contention. */
public final class WinnerDecider {
    private WinnerDecider() {}

    /** An empty optional keeps the game running. An empty winner list represents a draw. */
    public static Optional<List<Participant>> decide(Collection<Participant> roster, boolean timeExpired) {
        return decide(roster, timeExpired, WinnerDecider::side);
    }

    /** Resolves winners with a game-specific side assignment, such as a hidden mole team. */
    public static Optional<List<Participant>> decide(Collection<Participant> roster, boolean timeExpired,
                                                       Function<Participant, String> side) {
        String survivingSide = null;
        for (Participant participant : roster) {
            if (!active(participant)) continue;
            String candidate = side.apply(participant);
            if (survivingSide != null && !survivingSide.equals(candidate)) {
                return timeExpired ? Optional.of(List.of()) : Optional.empty();
            }
            survivingSide = candidate;
        }
        if (survivingSide == null) return Optional.of(List.of());
        String winner = survivingSide;
        return Optional.of(roster.stream().filter(p -> p.state() != State.SPECTATING)
                .filter(p -> winner.equals(side.apply(p))).toList());
    }

    /** Standard competition side, with distinct keys for ordinary teams and unassigned entrants. */
    public static String side(Participant participant) {
        return participant.team().map(team -> "team:" + team.id()).orElseGet(() -> "player:" + participant.uuid());
    }

    /** Offline players remain in contention until the disconnect deadline. */
    public static boolean active(Participant player) {
        return player.state() == State.ALIVE || player.state() == State.DISCONNECTED;
    }

}
