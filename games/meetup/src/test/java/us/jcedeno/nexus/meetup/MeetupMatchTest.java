package us.jcedeno.nexus.meetup;

import java.time.Duration;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.plugin.ServicePriority;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MeetupMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;
    private MeetupMatch gameMatch;
    private final CosmeticHooks cosmetics = mock(CosmeticHooks.class);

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
        var projectile = mock(Projectile.class);
        when(projectile.getShooter()).thenReturn(winner);
        new ProjectileLaunchEvent(projectile).callEvent();
        verify(cosmetics).projectile(winner, projectile);

        var at = runnerUp.getLocation();
        match.death(runnerUp, DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(winner).build());
        match.awaitPhase("ending", 3);
        verify(cosmetics).death(runnerUp, at);
        verify(cosmetics).victory(List.of(winner), Duration.ofSeconds(15));
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getMode()).isEqualTo(mode);
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap()).containsEntry("wins", 1L).containsEntry("games_played", 1L);
            assertThat(result.getStatsOrThrow(runnerUp.getUniqueId().toString()).getDeltasMap())
                .containsEntry("deaths", 1L).containsEntry("losses", 1L).containsEntry("games_played", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    @Test
    void modernLoadoutKeepsBowlessAndAddsMacesAndWindCharges() {
        var settings = MeetupSettings.read(MatchDriver.yaml(getClass(), "config.yml"), Map.of());
        var config = MatchDriver.yaml(getClass(), "kits-modern.yml");
        config.set("supplies", config.getMapList("supplies").stream()
            .filter(row -> !Boolean.TRUE.equals(row.get("head"))).toList());
        var kits = new MeetupKits(config, settings);
        var name = net.kyori.adventure.text.Component.empty();
        var materials = java.util.stream.LongStream.range(0, 32).boxed()
            .flatMap(seed -> kits.roll(seed, null, name).items().stream())
            .map(org.bukkit.inventory.ItemStack::getType).toList();
        assertThat(materials).contains(org.bukkit.Material.MACE, org.bukkit.Material.WIND_CHARGE, org.bukkit.Material.CROSSBOW);
        assertThat(kits.roll(0, Scenario.BOWLESS, name).items()).extracting(org.bukkit.inventory.ItemStack::getType)
            .doesNotContain(org.bukkit.Material.CROSSBOW, org.bukkit.Material.ARROW);
    }

    @Test void losingTheOpponentBeforeScatterReleaseRecyclesWithoutReportingAMatch() {
        start("solo");
        match.join("Aster");
        var departing = match.join("Birch");
        match.awaitPhase("scatter", 30);
        departing.disconnect();
        match.awaitPhase("ending", 3);
        match.tick(2);
        assertThat(core.status().results()).isEmpty();
        assertThat(core.status().shutdowns()).hasSize(1);
    }

    @Test void aMatchmakingPartyStaysTogetherWhenAnOpponentArrives() {
        start("teams-4");
        var first = match.join("Aster");
        var second = match.join("Birch");
        var party = List.of(first.getUniqueId(), second.getUniqueId());
        gameMatch.assigned(new Arrival(first.getUniqueId(), "party-ticket", "teams-4", party, 1));
        gameMatch.assigned(new Arrival(second.getUniqueId(), "party-ticket", "teams-4", party, 1));
        match.tick(25);
        match.expectState(GameState.GAME_STATE_WAITING);

        var opponent = match.join("Cedar");
        match.awaitPhase("fight", 60);
        var teams = match.session().teams();
        assertThat(teams.teamOf(first.getUniqueId())).isPresent().isEqualTo(teams.teamOf(second.getUniqueId()))
            .isNotEqualTo(teams.teamOf(opponent.getUniqueId()));
    }

    private void start(String mode) {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            paper.server().getServicesManager().register(CosmeticHooks.class, cosmetics, plugin, ServicePriority.Normal);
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
                gameMatch = new MeetupMatch(plugin, session, core, rules, arena, kits);
                paper.server().getPluginManager().registerEvents(new MeetupRules(gameMatch), plugin);
                return gameMatch.initial();
            });
            match = new MatchDriver(paper.server(), game);
        });
    }
}
