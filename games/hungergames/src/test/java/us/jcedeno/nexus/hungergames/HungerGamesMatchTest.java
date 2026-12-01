package us.jcedeno.nexus.hungergames;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class HungerGamesMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;

    @Test void theLastTributeWinsAndTheInstanceRecycles() {
        start();
        match.expectState(GameState.GAME_STATE_WAITING);
        var winner = match.join("Aster");
        var runnerUp = match.join("Birch");
        match.awaitPhase("countdown", 120);
        match.expectState(GameState.GAME_STATE_STARTING);
        match.awaitPhase("grace", 45);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        match.death(runnerUp, DamageSource.builder(DamageType.FALL).build());
        match.awaitPhase("ending", 25);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getParticipantsList()).extracting(PlayerRef::getName).containsExactly("Aster", "Birch");
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap()).containsEntry("wins", 1L);
            assertThat(result.getStatsOrThrow(runnerUp.getUniqueId().toString()).getDeltasMap()).containsEntry("deaths", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    private void start() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var settings = Map.of("hungergames.seed", "17", "hungergames.radius", "64", "hungergames.houses", "3",
                "hungergames.min-players", "2", "hungergames.lobby-countdown", "1", "hungergames.pedestal-countdown", "1");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("hungergames", ServerKind.SERVER_KIND_MINIGAME,
                4, Optional.empty(), settings), false);
            var rules = Rules.load(config, settings, core.context().maxPlayers());
            var loot = new LootCatalog(MatchDriver.yaml(getClass(), "loot.yml"));
            var game = GameBootstrap.start(plugin, new GameDefinition("hungergames", "Hunger Games", 2, 4, List.of("solo")), session -> {
                var contest = new Match(plugin, session, core, rules, loot);
                paper.server().getPluginManager().registerEvents(contest.events, plugin);
                return contest.phase(Match.Stage.WAITING);
            });
            match = new MatchDriver(paper.server(), game);
        });
    }
}
