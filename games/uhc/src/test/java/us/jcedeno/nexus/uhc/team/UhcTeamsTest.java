package us.jcedeno.nexus.uhc.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;

class UhcTeamsTest {
    @Test
    void randomTo10KeepsTwoSidesWhenTheRosterIsSmallerThanOneTeam() {
        var entrants = entrants(5);
        var settings = SettingsFixtures.rules(Map.of("game.mode", "teams-10"));
        var teams = new UhcTeams(settings, () -> entrants, entrants::contains);
        teams.autoAssign();
        assertThat(teams.teams()).hasSize(2);
        assertThat(teams.teams().stream().map(team -> team.members().size())).containsExactlyInAnyOrder(2, 3);
    }

    @Test
    void redAndBlueRecoversFromAOneSidedRoster() {
        var entrants = entrants(4);
        var settings = SettingsFixtures.rules(Map.of("uhc.team-mode", "red-vs-blue"));
        var teams = new UhcTeams(settings, () -> entrants, entrants::contains);
        var red = teams.teams().iterator().next();
        entrants.forEach(entrant -> teams.join(red, entrant));
        teams.autoAssign();
        assertThat(teams.teams()).allMatch(team -> team.alive() && !team.members().isEmpty());
    }

    @Test
    void ffaAssignsASeparateTeamToEveryEntrantForScenarioStorage() {
        var entrants = entrants(3);
        var teams = new UhcTeams(SettingsFixtures.rules(Map.of()), () -> entrants, entrants::contains);
        teams.autoAssign();
        assertThat(teams.teams()).hasSize(3).allMatch(team -> team.members().size() == 1);
    }

    private static List<UUID> entrants(int count) {
        return IntStream.range(0, count).mapToObj(ignored -> UUID.randomUUID()).toList();
    }
}
