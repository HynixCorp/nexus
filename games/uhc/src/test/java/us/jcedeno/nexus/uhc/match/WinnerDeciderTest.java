package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.game.participant.Participant.State.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;

class WinnerDeciderTest {
    @Test
    void offlineOpponentPreventsWinUntilDisqualified() {
        Participant player = player(ALIVE, null);
        Participant opponent = player(DISCONNECTED, null);
        assertThat(WinnerDecider.decide(List.of(player, opponent), false)).isEmpty();
        when(opponent.state()).thenReturn(ELIMINATED);
        assertThat(WinnerDecider.decide(List.of(player, opponent), false)).contains(List.of(player));
    }

    @Test
    void awardsTheTeamIncludingItsEliminatedMembersButExcludesSpectators() {
        var red = team("red");
        Participant last = player(DISCONNECTED, red);
        Participant teammate = player(ELIMINATED, red);
        Participant spectator = player(SPECTATING, red);
        Participant opponent = player(ELIMINATED, team("blue"));
        assertThat(WinnerDecider.decide(List.of(last, teammate, spectator, opponent), false))
                .contains(List.of(last, teammate));
    }

    @Test
    void nobodyAliveOrSeveralSidesAtTheDeadlineIsADraw() {
        assertThat(WinnerDecider.decide(List.of(player(ELIMINATED, null)), false)).contains(List.of());
        assertThat(WinnerDecider.decide(List.of(player(ALIVE, team("red")), player(ALIVE, team("blue"))), true))
                .contains(List.of());
    }

    @Test
    void hiddenSidesKeepTheMatchRunningInsideOnePublicTeamAndAwardAcrossTeams() {
        var red = team("red");
        var blue = team("blue");
        Participant loyal = player(ALIVE, red);
        Participant redMole = player(ALIVE, red);
        Participant blueMole = player(ELIMINATED, blue);
        java.util.function.Function<Participant, String> side = p ->
                p == redMole || p == blueMole ? "mole:1" : WinnerDecider.side(p);

        assertThat(WinnerDecider.decide(List.of(loyal, redMole, blueMole), false, side)).isEmpty();
        when(loyal.state()).thenReturn(ELIMINATED);
        assertThat(WinnerDecider.decide(List.of(loyal, redMole, blueMole), false, side))
                .contains(List.of(redMole, blueMole));
    }

    private static Participant player(Participant.State state, Team team) {
        Participant player = mock(Participant.class);
        when(player.uuid()).thenReturn(UUID.randomUUID());
        when(player.state()).thenReturn(state);
        when(player.team()).thenReturn(Optional.ofNullable(team));
        return player;
    }

    private static Team team(String id) {
        Team team = mock(Team.class);
        when(team.id()).thenReturn(id);
        return team;
    }
}
