package us.jcedeno.nexus.bedwars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ListValue;
import com.google.protobuf.Value;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.bukkit.Material;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.scheduler.ScheduledTask;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class BedWarsMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private BedWarsMatch game;
    private MatchDriver driver;

    @Test void enemyBedBreakAndFinalVoidKillAreReportedOnce() throws Exception {
        setup(Map.of());
        var red = driver.join("Red");
        var blue = driver.join("Blue");
        start();
        var home = game.team(blue);
        var bed = game.arena.block(home.base.bed());
        var head = game.arena.block(home.base.bed().shift(home.base.inward(), 1));
        new BlockBreakEvent(bed, blue).callEvent();
        assertThat(home.hasBed()).isTrue();
        new BlockBreakEvent(bed, red).callEvent();
        new BlockBreakEvent(head, red).callEvent();
        assertThat(home.hasBed()).isFalse();
        assertThat(bed.getType().isAir()).isTrue();
        assertThat(head.getType().isAir()).isTrue();

        game.session.recordKnockback(red, blue);
        driver.death(blue, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        driver.awaitPhase("ending", 3);
        var result = core.status().results().getFirst();
        assertThat(result.getMode()).isEqualTo("solo");
        assertThat(result.getStatsOrThrow(red.getUniqueId().toString()).getDeltasMap())
            .containsEntry("games_played", 1L).containsEntry("kills", 1L).containsEntry("final_kills", 1L)
            .containsEntry("beds_broken", 1L).containsEntry("wins", 1L);
        assertThat(result.getStatsOrThrow(blue.getUniqueId().toString()).getDeltasMap())
            .containsEntry("deaths", 1L).containsEntry("final_deaths", 1L)
            .containsEntry("beds_lost", 1L).containsEntry("losses", 1L);
    }

    @Test void aRespawnableDeathConsumesHistoryAndTheTeamIsReservedDuringReconnectGrace() throws Exception {
        setup(Map.of("game.disconnect-grace-seconds", "10", "bedwars.respawn-seconds", "1"));
        var attacker = driver.join("Attacker");
        var victim = driver.join("Victim");
        start();
        var team = game.team(victim);
        game.session.recordKnockback(attacker, victim);
        driver.death(victim, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        assertThat(game.life(victim).dead()).isTrue();
        assertThat(game.session.participant(attacker.getUniqueId()).orElseThrow().stat("kills")).isEqualTo(1);
        victim.disconnect();
        driver.tick(21);
        assertThat(team.roster.alive()).isTrue();
        victim.reconnect();
        assertThat(game.team(victim)).isSameAs(team);
        assertThat(game.life(victim).dead()).isFalse();

        new BlockBreakEvent(game.arena.block(team.base.bed()), attacker).callEvent();
        driver.death(victim, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        driver.awaitPhase("ending", 3);
        var result = core.status().results().getFirst();
        assertThat(result.getStatsOrThrow(attacker.getUniqueId().toString()).getDeltasMap())
            .containsEntry("kills", 1L).doesNotContainKey("final_kills");
        assertThat(result.getStatsOrThrow(victim.getUniqueId().toString()).getDeltasMap())
            .containsEntry("deaths", 2L).containsEntry("final_deaths", 1L);
    }

    @Test void eggHitsRespectOwnershipAndCooldownAndPreserveAnEarnedRespawn() throws Exception {
        setup(Map.of("game.mode", "eggwars-solo", "bedwars.eggwars.hits", "2",
            "bedwars.eggwars.hit-cooldown-ticks", "6", "bedwars.respawn-seconds", "1"));
        var attacker = driver.join("Attacker");
        var defender = driver.join("Defender");
        start();
        var home = game.team(defender);
        var egg = game.arena.block(home.base.bed());
        assertThat(egg.getType()).isEqualTo(Material.DRAGON_EGG);
        interact(defender, egg, Action.LEFT_CLICK_BLOCK);
        interact(attacker, egg, Action.RIGHT_CLICK_BLOCK);
        assertThat(new BlockBreakEvent(egg, attacker).callEvent()).isFalse();
        interact(attacker, egg, Action.LEFT_CLICK_BLOCK);
        driver.tick(5);
        interact(attacker, egg, Action.LEFT_CLICK_BLOCK);
        assertThat(home.hasBed()).isTrue();
        driver.death(defender, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        assertThat(game.life(defender).dead()).isTrue();
        driver.tick(1);
        interact(attacker, egg, Action.LEFT_CLICK_BLOCK);
        assertThat(egg.getType().isAir()).isTrue();
        assertThat(home.hasBed()).isFalse();
        driver.tick(20);
        assertThat(game.fighter(defender)).isTrue();
        game.session.recordKnockback(attacker, defender);
        driver.death(defender, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        driver.awaitPhase("ending", 3);
        var result = core.status().results().getFirst();
        assertThat(result.getMode()).isEqualTo("eggwars-solo");
        assertThat(result.getStatsOrThrow(attacker.getUniqueId().toString()).getDeltasMap())
            .containsEntry("eggs_broken", 1L).containsEntry("final_kills", 1L).containsEntry("wins", 1L)
            .doesNotContainKey("beds_broken");
        assertThat(result.getStatsOrThrow(defender.getUniqueId().toString()).getDeltasMap())
            .containsEntry("eggs_lost", 1L).containsEntry("deaths", 2L).containsEntry("final_deaths", 1L);
    }

    @Test void eggGeneratorsChargeForEachTierAndTheAutoForgeInstallsOnlyAtHome() throws Exception {
        setup(Map.of("game.mode", "eggwars-solo"));
        var buyer = driver.join("Buyer");
        var rival = driver.join("Rival");
        start();
        var home = game.team(buyer);
        var inventory = buyer.getInventory();
        var pad = game.arena.block(home.base.forge().offset(0, -1, 0));
        interact(buyer, pad, Action.RIGHT_CLICK_BLOCK);
        assertThat(home.progress.level(ShopCatalog.Upgrade.FORGE)).isZero();
        inventory.addItem(ItemStack.of(Material.DIAMOND, 12));
        interact(buyer, pad, Action.RIGHT_CLICK_BLOCK);
        assertThat(home.progress.level(ShopCatalog.Upgrade.FORGE)).isEqualTo(1);
        var mid = game.arena.block(game.arena.plan().diamond.getFirst().offset(0, -1, 0));
        for (int i = 0; i < 3; i++) interact(buyer, mid, Action.RIGHT_CLICK_BLOCK);
        assertThat(inventory.containsAtLeast(ItemStack.of(Material.DIAMOND), 4)).isTrue();
        assertThat(inventory.containsAtLeast(ItemStack.of(Material.DIAMOND), 5)).isFalse();
        // At tier three the first public diamond arrives at 15 seconds, before the 30-second base interval.
        driver.tick(301);
        assertThat(game.arena.world().getEntitiesByClass(org.bukkit.entity.Item.class))
            .anyMatch(item -> item.getItemStack().getType() == Material.DIAMOND
                && item.getLocation().distanceSquared(mid.getLocation()) < 9);
        driver.tick(300);
        assertThat(game.arena.world().getEntitiesByClass(org.bukkit.entity.Item.class)).filteredOn(item ->
            item.getItemStack().getType() == Material.DIAMOND && item.getLocation().distanceSquared(mid.getLocation()) < 9)
            .hasSize(2);
        assertThat(game.shops.catalog.find("wind-charge").available(game.settings.mutator(), 0)).isTrue();
        var terminal = game.arena.block(home.base.crafter());
        rival.getInventory().addItem(ItemStack.of(Material.DIAMOND, 3));
        interact(rival, terminal, Action.RIGHT_CLICK_BLOCK);
        assertThat(terminal.getType()).isEqualTo(Material.SMITHING_TABLE);
        interact(buyer, terminal, Action.RIGHT_CLICK_BLOCK);
        assertThat(terminal.getType()).isEqualTo(Material.CRAFTER);
        var device = (org.bukkit.block.Crafter) terminal.getState(false);
        device.getInventory().addItem(ItemStack.of(Material.IRON_INGOT, 4));
        driver.tick(200);
        var output = ((org.bukkit.block.Crafter) terminal.getState(false)).getInventory();
        assertThat(output.contains(Material.IRON_INGOT)).isFalse();
        assertThat(output.containsAtLeast(ItemStack.of(Material.END_STONE_BRICKS), 1)).isTrue();
        assertThat(inventory.containsAtLeast(ItemStack.of(Material.DIAMOND), 1)).isTrue();
        assertThat(inventory.containsAtLeast(ItemStack.of(Material.DIAMOND), 2)).isFalse();
    }

    private static void interact(Player player, Block block, Action action) {
        new PlayerInteractEvent(player, action, null, block, BlockFace.UP, EquipmentSlot.HAND).callEvent();
    }

    @Test void timedBedDestructionAffectsBothTeamsWithoutAnAttacker() throws Exception {
        setup(Map.of("bedwars.sudden-death-seconds", "2", "bedwars.dragons-seconds", "20"));
        var first = driver.join("Aster");
        var second = driver.join("Birch");
        start();
        assertThat(game.team(first).hasBed()).isTrue();
        driver.tick(40);
        assertThat(game.teams()).noneMatch(BedWarsTeam::hasBed);
        for (var player : List.of(first, second)) {
            var participant = game.session.participant(player.getUniqueId()).orElseThrow();
            assertThat(participant.stat("beds_lost")).isEqualTo(1);
            assertThat(participant.stat("beds_broken")).isZero();
        }
    }

    @Test void shopSpendsResourcesAndGivesTheBuyersTeamWool() throws Exception {
        setup(Map.of());
        var buyer = driver.join("Buyer");
        driver.join("Opponent");
        start();
        var team = game.team(buyer);
        var wool = game.shops.catalog.find("wool");
        var inventory = buyer.getInventory();
        inventory.addItem(ItemStack.of(Material.IRON_INGOT, 3));
        assertThat(game.shops.purchase(buyer, team, wool)).isEqualTo(ShopTransaction.Result.FUNDS);
        inventory.addItem(ItemStack.of(Material.IRON_INGOT, 1));
        assertThat(game.shops.purchase(buyer, team, wool)).isEqualTo(ShopTransaction.Result.OK);
        assertThat(inventory.containsAtLeast(ItemStack.of(team.base.colour().block("WOOL")), 16)).isTrue();
        assertThat(inventory.contains(Material.IRON_INGOT)).isFalse();
    }

    @Test void anExpiredDisconnectEliminatesTheTeamAndOnlyAllowsSpectating() throws Exception {
        setup(Map.of("game.disconnect-grace-seconds", "1"));
        var winner = driver.join("Winner");
        var quitter = driver.join("Quitter");
        start();
        quitter.disconnect();
        driver.tick(19);
        assertThat(game.team(quitter).roster.alive()).isTrue();
        driver.awaitPhase("ending", 3);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinners(0).getName()).isEqualTo(winner.getName());
            assertThat(result.getStatsOrThrow(quitter.getUniqueId().toString()).getDeltasMap())
                .containsEntry("deaths", 1L).containsEntry("final_deaths", 1L);
        });
        quitter.reconnect();
        assertThat(quitter.getGameMode()).isEqualTo(GameMode.SPECTATOR);
    }

    @Test void quickBuyLoadsOrderedKnownOffersAndKeepsEditsAfterAConflict() {
        setup(Map.of());
        var preferences = mock(PaperPreferences.class);
        var watch = mock(PaperPreferences.Watch.class);
        var loaded = new AtomicReference<BiConsumer<Player, ListPreferencesResponse>>();
        when(preferences.watch(eq(game.plugin), eq("bedwars.quickbuy"), any(), any())).thenAnswer(call -> {
            loaded.set(call.getArgument(2));
            return watch;
        });
        game.shops.bind(preferences);

        var player = driver.join("Shopper");
        assertThat(game.shops.quick(player)).startsWith("wool", "stone-sword");
        loaded.get().accept(player, quickBuyState(3, "bow", "old-offer", "wool", "bow"));
        assertThat(game.shops.quick(player)).containsExactly("bow", "wool");

        var edited = quickBuyState(4, "bow", "wool", "iron-sword").getDocuments(0);
        when(watch.save(player, 0, edited.getData())).thenReturn(CompletableFuture.completedFuture(edited));
        assertThat(game.shops.toggleQuickBuy(player, "iron-sword").join()).isEqualTo(edited);

        var conflict = new NexusRpcException("aborted", "changed");
        var withoutBow = quickBuyState(5, "wool", "iron-sword").getDocuments(0);
        when(watch.save(player, 0, withoutBow.getData())).thenReturn(CompletableFuture.failedFuture(conflict));
        assertThat(game.shops.toggleQuickBuy(player, "bow")).isCompletedExceptionally();
        loaded.get().accept(player, quickBuyState(6, "stone-sword"));

        assertThat(game.shops.quick(player)).containsExactly("wool", "iron-sword");
    }

    private static ListPreferencesResponse quickBuyState(long version, String... offers) {
        var data = ListValue.newBuilder();
        for (String offer : offers) data.addValues(Value.newBuilder().setStringValue(offer));
        return ListPreferencesResponse.newBuilder().setWritableSlots(1)
            .addDocuments(PreferenceDocument.newBuilder().setSlot(0).setVersion(version).setData(data.build().toByteString()))
            .build();
    }

    private void setup(Map<String, String> options) {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var overrides = new java.util.HashMap<>(options);
            overrides.put("game.countdown-seconds", "1");
            overrides.put("bedwars.respawn-protection-seconds", "0");
            overrides.put("bedwars.mutator", "none");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("bedwars", ServerKind.SERVER_KIND_MINIGAME,
                8, Optional.empty(), overrides), false);
            var settings = BedWarsSettings.load(new GameSettings(overrides, config), 8, LocalDate.of(2026, 12, 2));
            var catalog = new ShopCatalog(MatchDriver.yaml(getClass(), "shop.yml"));
            var session = GameBootstrap.start(plugin, new GameDefinition("bedwars", "Bed Wars", 2, 8, List.of("solo")), live -> {
                game = new BedWarsMatch(plugin, core, live, settings, catalog);
                paper.server().getPluginManager().registerEvents(new BedWarsEvents(game), plugin);
                return game.waiting();
            });
            driver = new MatchDriver(paper.server(), session);
        });
    }

    private void start() throws Exception {
        var planner = paper.server().getScheduler().getPendingTasks().stream().filter(task -> !task.isSync())
            .map(ScheduledTask.class::cast).findFirst().orElseThrow();
        planner.cancel();
        CompletableFuture.runAsync(planner.getRunnable()).get(5, TimeUnit.SECONDS);
        driver.awaitPhase("battle", 150);
    }
}
