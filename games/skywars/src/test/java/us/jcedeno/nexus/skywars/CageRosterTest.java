package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CageRosterTest {
    private final UUID first = new UUID(0, 1);
    private final UUID second = new UUID(0, 2);
    private final UUID third = new UUID(0, 3);
    private final UUID fourth = new UUID(0, 4);

    @Test
    void preformedTeamStaysTogetherWithAnotherOpponentOnline() {
        var roster = new CageRoster(6, 4);
        roster.initialize(List.of(List.of(first, second), List.of(third)), Set.of(first, second, third));
        // Move the ungrouped player to the opposing cage before splitting the preformed team.
        assertThat(roster.teammates(first, second)).isTrue();
        assertThat(roster.teammates(first, third)).isFalse();
    }

    @Test
    void separatesOnlineOpponentsEvenWhenOtherCagesAreFullyReserved() {
        var roster = new CageRoster(2, 2);
        roster.initialize(List.of(List.of(first, second), List.of(third, fourth)), Set.of(first, second));
        assertThat(roster.groups(Set.of(first, second))).hasSize(2);
        assertThat(Set.of(roster.seat(first), roster.seat(second), roster.seat(third), roster.seat(fourth)))
            .hasSize(4);
    }

    @Test
    void retainsReconnectSeatsAndFillsOnlyVacantSeatsForLateJoins() {
        var roster = new CageRoster(2, 2);
        roster.initialize(List.of(List.of(first), List.of(second)), Set.of(first, second));
        var reconnecting = roster.seat(first);
        var reclaimed = roster.seat(second);
        roster.retain(Set.of(first));
        roster.assign(third);
        assertThat(roster.assign(fourth)).isEqualTo(reclaimed);
        assertThat(roster.assign(first)).isEqualTo(reconnecting);
    }
}
