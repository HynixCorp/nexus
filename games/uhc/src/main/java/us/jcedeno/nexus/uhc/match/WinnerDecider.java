package us.jcedeno.nexus.uhc.match;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;

/** Winner selection shared by solos and teams, with disconnects still in contention. */
public final class WinnerDecider {
    private WinnerDecider() {}

    /** An empty optional keeps the game running. An empty winner list represents a draw. */
    public static Optional<List<Participant>> decide(Collection<Participant> roster, boolean timeExpired) {
        List<Participant> active = roster.stream().filter(WinnerDecider::active).toList();
        if (active.isEmpty()) {
            return Optional.of(List.of());
        }
        Participant leader = active.getFirst();
        if (active.stream().anyMatch(other -> !sameSide(leader, other))) {
            return timeExpired ? Optional.of(List.of()) : Optional.empty();
        }
        return Optional.of(roster.stream().filter(p -> p.state() != State.SPECTATING)
                .filter(p -> sameSide(leader, p)).toList());
    }

    /** Offline players remain in contention until the disconnect deadline. */
    public static boolean active(Participant player) {
        return player.state() == State.ALIVE || player.state() == State.DISCONNECTED;
    }

    private static boolean sameSide(Participant first, Participant second) {
        return first.uuid().equals(second.uuid())
                || first.team().flatMap(team -> second.team().map(other -> team.id().equals(other.id()))).orElse(false);
    }
}
