package us.jcedeno.nexus.fightclub;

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
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.world.DuelRings;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class ClubMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;

    @Test void duelDeathAdvancesTheWinnerAndRecyclesTheServer() {
        start();
        match.expectState(GameState.GAME_STATE_WAITING);
        var winner = match.join("Aster");
        var runnerUp = match.join("Birch");
        match.awaitPhase("countdown", 30);
        match.expectState(GameState.GAME_STATE_STARTING);
        match.awaitPhase("tournament", 25);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        match.death(runnerUp, DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(winner).build());
        match.awaitPhase("ending", 3);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getParticipantsList()).extracting(PlayerRef::getName).containsExactly("Aster", "Birch");
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap())
                .containsEntry("rounds_won", 1L).containsEntry("wins", 1L);
        });
        assertThat(core.status().heartbeats()).extracting(FakeNexusApi.Heartbeat::state).containsSubsequence(
            GameState.GAME_STATE_WAITING, GameState.GAME_STATE_STARTING,
            GameState.GAME_STATE_IN_GAME, GameState.GAME_STATE_ENDING);
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    private void start() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("fightclub", ServerKind.SERVER_KIND_MINIGAME,
                2, Optional.empty(), Map.of("fightclub.countdown-seconds", "1")), false);
            var kits = new Equipment(MatchDriver.yaml(getClass(), "kits.yml"), "classic");
            var rings = new DuelRings(plugin, 2, 512);
            var game = GameBootstrap.start(plugin, new GameDefinition("fightclub", "FightClub", 2, 2, List.of("solo")), session -> {
                var club = new ClubMatch(session, core, rings, kits, GameSettings.of(session));
                paper.server().getPluginManager().registerEvents(new ClubEvents(club), plugin);
                return club.lobby(false);
            });
            match = new MatchDriver(paper.server(), game);
        });
    }
}
