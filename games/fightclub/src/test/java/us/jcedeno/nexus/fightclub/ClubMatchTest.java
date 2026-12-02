package us.jcedeno.nexus.fightclub;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClubMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;
    private final CosmeticHooks cosmetics = mock(CosmeticHooks.class);

    @Test void duelDeathAdvancesTheWinnerAndRecyclesTheServer() {
        start();
        match.expectState(GameState.GAME_STATE_WAITING);
        var winner = match.join("Aster");
        var runnerUp = match.join("Birch");
        match.awaitPhase("countdown", 30);
        match.expectState(GameState.GAME_STATE_STARTING);
        match.awaitPhase("tournament", 25);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        var projectile = mock(Projectile.class);
        when(projectile.getShooter()).thenReturn(winner);
        when(projectile.getPersistentDataContainer()).thenReturn(winner.getPersistentDataContainer());
        new ProjectileLaunchEvent(projectile).callEvent();
        verify(cosmetics).projectile(winner, projectile);

        var at = runnerUp.getLocation();
        match.death(runnerUp, DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(winner).build());
        match.awaitPhase("ending", 3);
        verify(cosmetics).death(runnerUp, at);
        verify(cosmetics).victory(List.of(winner), Duration.ofSeconds(15));
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getParticipantsList()).extracting(PlayerRef::getName).containsExactly("Aster", "Birch");
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap())
                .containsEntry("rounds_won", 1L).containsEntry("wins", 1L).containsEntry("games_played", 1L);
            assertThat(result.getStatsOrThrow(runnerUp.getUniqueId().toString()).getDeltasMap())
                .containsEntry("deaths", 1L).containsEntry("losses", 1L).containsEntry("games_played", 1L);
        });
        assertThat(core.status().heartbeats()).extracting(FakeNexusApi.Heartbeat::state).containsSubsequence(
            GameState.GAME_STATE_WAITING, GameState.GAME_STATE_STARTING,
            GameState.GAME_STATE_IN_GAME, GameState.GAME_STATE_ENDING);
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    @Test void modernRoundGearRotatesForEachDuel() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var p = paper.server().addPlayer();
            var modern = new Equipment(MatchDriver.yaml(getClass(), "kits-modern.yml"), "modern");
            modern.start(p);
            modern.equipRound(p, 1);
            assertThat(p.getInventory().getItemInMainHand().getType()).isEqualTo(org.bukkit.Material.IRON_AXE);
            assertThat(p.getInventory().getItemInOffHand().getType()).isEqualTo(org.bukkit.Material.SHIELD);
            p.getInventory().setItem(4, p.getInventory().getItemInMainHand());
            p.getInventory().setItem(5, p.getInventory().getItemInOffHand());
            modern.equipRound(p, 2);
            assertThat(p.getInventory().contains(org.bukkit.Material.IRON_AXE)).isFalse();
            assertThat(p.getInventory().contains(org.bukkit.Material.SHIELD)).isFalse();
            assertThat(p.getInventory().getItemInMainHand().getType()).isEqualTo(org.bukkit.Material.MACE);
            assertThat(p.getInventory().getItemInOffHand().getType()).isEqualTo(org.bukkit.Material.WIND_CHARGE);
        });
    }

    private void start() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            paper.server().getServicesManager().register(CosmeticHooks.class, cosmetics, plugin, ServicePriority.Normal);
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
