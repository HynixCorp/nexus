package us.jcedeno.nexus.meetup;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class MeetupMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;

    @ParameterizedTest
    @ValueSource(strings = {"teams", "teams-4"})
    void smallTeamMatchesUseSharedSidesAndReportTheOriginalMode(String mode) {
        start(mode);
        match.expectState(GameState.GAME_STATE_WAITING);
        var winner = match.join("Aster");
        var runnerUp = match.join("Birch");
        assertThat(match.session().teams().teamSize()).isEqualTo(4);
        match.awaitPhase("countdown", 5);
        match.expectState(GameState.GAME_STATE_STARTING);
        match.awaitPhase("fight", 50);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        var teams = match.session().teams();
        assertThat(teams.teamOf(winner.getUniqueId())).isPresent().isNotEqualTo(teams.teamOf(runnerUp.getUniqueId()));
        match.death(runnerUp, DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(winner).build());
        match.awaitPhase("ending", 3);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getMode()).isEqualTo(mode);
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap()).containsEntry("wins", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    private void start(String mode) {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var settings = Map.of("game.mode", mode, "meetup.countdown-seconds", "1", "meetup.freeze-seconds", "1",
                "meetup.voting", "false");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("meetup", ServerKind.SERVER_KIND_MINIGAME,
                8, Optional.empty(), settings), false);
            var rules = MeetupSettings.read(config, settings);
            var kitConfig = MatchDriver.yaml(getClass(), "kits.yml");
            // MockBukkit omits vanilla consumable components. Keep the shipped gear and ordinary supplies.
            kitConfig.set("supplies", kitConfig.getMapList("supplies").stream()
                .filter(row -> !Boolean.TRUE.equals(row.get("head"))).toList());
            var kits = new MeetupKits(kitConfig, rules);
            var arena = new MeetupArena();
            var definition = new GameDefinition("meetup", "Meetup", 2, 8, List.of("solo", "duos", "teams", "teams-4"));
            var game = GameBootstrap.start(plugin, definition, MeetupPlugin.TEAM_ALIASES, session -> {
                var meetup = new MeetupMatch(plugin, session, core, rules, arena, kits);
                paper.server().getPluginManager().registerEvents(new MeetupRules(meetup), plugin);
                return meetup.initial();
            });
            match = new MatchDriver(paper.server(), game);
        });
    }
}
