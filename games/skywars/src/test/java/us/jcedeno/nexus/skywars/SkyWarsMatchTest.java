package us.jcedeno.nexus.skywars;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Snowball;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.scheduler.ScheduledTask;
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
import static org.mockito.Mockito.when;

class SkyWarsMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;

    @Test void aSnowballVoidKillIsCreditedBeforeTheWinnerIsReported() throws Exception {
        start();
        match.expectState(GameState.GAME_STATE_WAITING);
        var winner = match.join("Aster");
        var runnerUp = match.join("Birch");
        // Run the queued planner on a worker. MockBukkit's bulk wait cancels the session tick task.
        var planner = paper.server().getScheduler().getPendingTasks().stream().filter(task -> !task.isSync())
            .map(ScheduledTask.class::cast).findFirst().orElseThrow();
        planner.cancel();
        CompletableFuture.runAsync(planner.getRunnable()).get(5, TimeUnit.SECONDS);
        match.awaitPhase("cages", 100);
        match.expectState(GameState.GAME_STATE_STARTING);
        match.awaitPhase("playing", 30);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        var snowball = mock(Snowball.class);
        when(snowball.getWorld()).thenReturn(winner.getWorld());
        when(snowball.getShooter()).thenReturn(winner);
        when(snowball.getVelocity()).thenReturn(new Vector(1, 0, 0));
        new ProjectileHitEvent(snowball, runnerUp, null, null).callEvent();
        match.death(runnerUp, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        match.awaitPhase("ending", 3);

        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap())
                .containsEntry("kills", 1L).containsEntry("void_kills", 1L).containsEntry("wins", 1L)
                .doesNotContainKey("damage_dealt");
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    private void start() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var overrides = Map.of("skywars.seed", "17", "skywars.countdown-seconds", "1", "skywars.spawn-islands.solo", "2",
                "skywars.arena.side-islands", "0");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("skywars", ServerKind.SERVER_KIND_MINIGAME,
                2, Optional.empty(), overrides), false);
            var settings = SkyWarsSettings.load(config, overrides, 2);
            var loot = new SkyWarsLoot(MatchDriver.yaml(getClass(), "loot.yml"), settings.lootMode());
            var kits = new SkyWarsKits(MatchDriver.yaml(getClass(), "kits.yml"));
            var game = GameBootstrap.start(plugin, new GameDefinition("skywars", "SkyWars", 2, 2, List.of("solo")), session -> {
                var skywars = new SkyWarsMatch(plugin, session, core, settings, loot, kits);
                paper.server().getPluginManager().registerEvents(new SkyWarsEvents(skywars), plugin);
                return skywars.waitingPhase();
            });
            match = new MatchDriver(paper.server(), game);
        });
    }
}
