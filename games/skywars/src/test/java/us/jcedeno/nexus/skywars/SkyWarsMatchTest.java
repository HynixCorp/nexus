package us.jcedeno.nexus.skywars;

import java.time.Duration;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.plugin.ServicePriority;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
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
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;

class SkyWarsMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver match;
    private final CosmeticHooks cosmetics = mock(CosmeticHooks.class);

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
        assertThat(winner.getLocation().subtract(0, 1, 0).getBlock().getType()).isEqualTo(org.bukkit.Material.BLUE_STAINED_GLASS);
        match.awaitPhase("playing", 30);
        match.expectState(GameState.GAME_STATE_IN_GAME);

        var snowball = mock(Snowball.class);
        when(snowball.getWorld()).thenReturn(winner.getWorld());
        when(snowball.getShooter()).thenReturn(winner);
        when(snowball.getVelocity()).thenReturn(new Vector(1, 0, 0));
        new ProjectileHitEvent(snowball, runnerUp, null, null).callEvent();
        var projectile = mock(Projectile.class);
        when(projectile.getShooter()).thenReturn(winner);
        new ProjectileLaunchEvent(projectile).callEvent();
        verify(cosmetics).projectile(winner, projectile);

        match.death(runnerUp, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        match.awaitPhase("ending", 3);

        verify(cosmetics).death(eq(runnerUp), any());
        verify(cosmetics).kill(eq(winner), eq(runnerUp), any(), eq(true));
        verify(cosmetics).victory(List.of(winner), Duration.ofSeconds(15));
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap())
                .containsEntry("kills", 1L).containsEntry("void_kills", 1L).containsEntry("wins", 1L).containsEntry("games_played", 1L)
                .doesNotContainKey("damage_dealt");
            assertThat(result.getStatsOrThrow(runnerUp.getUniqueId().toString()).getDeltasMap())
                .containsEntry("deaths", 1L).containsEntry("losses", 1L).containsEntry("games_played", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    @Test void insaneChestRollsIncludeMacesWindChargesAndTrimmedArmor() {
        var loot = new SkyWarsLoot(MatchDriver.yaml(getClass(), "loot.yml"), SkyWarsSettings.LootMode.INSANE);
        var chest = org.bukkit.Bukkit.createInventory(null, 27);
        var items = new java.util.ArrayList<org.bukkit.inventory.ItemStack>();
        for (int seed = 0; seed < 24; seed++) {
            loot.fill(us.jcedeno.nexus.game.world.IslandLayout.Tier.CENTER, chest, new java.util.Random(seed));
            java.util.Arrays.stream(chest.getContents()).filter(java.util.Objects::nonNull).forEach(items::add);
        }
        assertThat(items).extracting(org.bukkit.inventory.ItemStack::getType)
            .contains(org.bukkit.Material.MACE, org.bukkit.Material.WIND_CHARGE);
        assertThat(items).anyMatch(item -> item.getItemMeta() instanceof org.bukkit.inventory.meta.ArmorMeta armor && armor.hasTrim());
    }

    private void start() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            paper.server().getServicesManager().register(CosmeticHooks.class, cosmetics, plugin, ServicePriority.Normal);
            when(cosmetics.cageBlock(org.mockito.ArgumentMatchers.any())).thenReturn(org.bukkit.Material.BLUE_STAINED_GLASS.createBlockData());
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
