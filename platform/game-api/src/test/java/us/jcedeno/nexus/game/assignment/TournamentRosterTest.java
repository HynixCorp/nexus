package us.jcedeno.nexus.game.assignment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.team.DefaultTeamService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class TournamentRosterTest {
    private static final String ARENA = "cup-weekend-1-1-1";

    @Test void requiresEveryPlayerToConfirmTheirAssignedSide() {
        UUID first = UUID.randomUUID();
        UUID teammate = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        UUID fourth = UUID.randomUUID();
        UUID viewer = UUID.randomUUID();
        var sideOne = List.of(first, teammate);
        var sideTwo = List.of(third, fourth);
        var roster = new TournamentRoster(context(sideOne, sideTwo));

        try (var bukkit = mockStatic(Bukkit.class)) {
            var connected = mock(Player.class);
            for (UUID id : List.of(first, teammate, third, fourth, viewer)) {
                bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(connected);
            }
            assertThat(roster.plays(viewer)).isFalse();
            assertThat(roster.confirm(new Arrival(first, ARENA + "-1", "doubles", List.of(first, viewer), 1))).isFalse();
            assertThat(roster.confirm(new Arrival(third, ARENA + "-1", "doubles", sideTwo, 1))).isFalse();
            for (UUID id : sideOne) {
                assertThat(roster.confirm(new Arrival(id, ARENA + "-1", "doubles", sideOne, 2))).isTrue();
            }
            assertThat(roster.ready()).isFalse();
            for (UUID id : sideTwo) {
                assertThat(roster.confirm(new Arrival(id, ARENA + "-2", "doubles", sideTwo, 2))).isTrue();
            }
            assertThat(roster.ready()).isTrue();
            roster.disconnected(teammate);
            assertThat(roster.ready()).isFalse();
        }
    }

    @Test void installsTheFixedTeamsOverExistingAssignments() {
        UUID first = UUID.randomUUID();
        UUID teammate = UUID.randomUUID();
        UUID opponent = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var service = new DefaultTeamService("doubles", () -> List.of(first, teammate, opponent, other), id -> true);
        service.join(service.create(first), opponent);
        service.join(service.create(teammate), other);
        new TournamentRoster(context(List.of(first, teammate), List.of(opponent, other))).assign(service);
        assertThat(service.teamOf(first).orElseThrow().members()).containsExactlyInAnyOrder(first, teammate);
        assertThat(service.teamOf(opponent).orElseThrow().members()).containsExactlyInAnyOrder(opponent, other);
    }

    private static ServerContext context(List<UUID> first, List<UUID> second) {
        var context = mock(ServerContext.class);
        when(context.serverId()).thenReturn(ARENA);
        when(context.setting("tournament.arena")).thenReturn(Optional.of(ARENA));
        when(context.setting("tournament.first")).thenReturn(Optional.of(first.getFirst() + "," + first.getLast()));
        when(context.setting("tournament.second")).thenReturn(Optional.of(second.getFirst() + "," + second.getLast()));
        return context;
    }
}
