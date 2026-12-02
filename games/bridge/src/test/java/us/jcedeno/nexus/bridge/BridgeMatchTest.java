package us.jcedeno.nexus.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class BridgeMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private BridgeMatch bridge;
    private MatchDriver match;
    private Player red;
    private Player blue;

    @Test void enemyGoalsResetTheRoundAndReportTheWinner() {
        start(Map.of("bridge.goals-to-win", "2"), false);
        var world = bridge.arena().world();
        var cage = red.getLocation().getBlock().getRelative(BlockFace.EAST);
        assertThat(cage.getType()).isEqualTo(Material.GLASS);
        match.tick(21);
        assertThat(cage.getType()).isEqualTo(Material.AIR);
        var placed = world.getBlockAt(0, 73, 1);
        assertThat(place(placed, red)).isFalse();
        move(red, bridge.arena().goal(Side.BLUE));
        assertThat(cage.getType()).isEqualTo(Material.GLASS);
        move(red, bridge.arena().goal(Side.BLUE));
        assertThat(core.status().results()).isEmpty();
        match.tick(21);
        assertThat(placed.getType()).isEqualTo(Material.AIR);
        assertThat(cage.getType()).isEqualTo(Material.AIR);
        move(red, bridge.arena().goal(Side.BLUE));

        var result = core.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
        assertThat(result.getStatsOrThrow(red.getUniqueId().toString()).getDeltasMap())
            .containsEntry("goals", 2L).containsEntry("wins", 1L).containsEntry("games_played", 1L);
        assertThat(result.getStatsOrThrow(blue.getUniqueId().toString()).getDeltasMap())
            .containsEntry("losses", 1L).containsEntry("games_played", 1L);
    }

    @Test void goalsCagesAndMapBlocksAreProtected() {
        start(Map.of(), false);
        match.tick(21);
        var world = bridge.arena().world();
        assertThat(place(world.getBlockAt(0, 73, 5), red)).isTrue();
        assertThat(place(world.getBlockAt(0, 79, 0), red)).isTrue();
        assertThat(place(bridge.arena().goal(Side.BLUE).getBlock().getRelative(0, 2, 0), red)).isTrue();
        assertThat(place(red.getLocation().getBlock(), red)).isTrue();
        assertThat(place(world.getBlockAt(0, 73, 0), red)).isFalse();
        assertThat(new BlockBreakEvent(world.getBlockAt(0, 73, 0), blue).callEvent()).isTrue();
        assertThat(new BlockBreakEvent(world.getBlockAt(0, 72, 0), blue).callEvent()).isFalse();
    }

    @Test @SuppressWarnings("removal")
    void voidDeathConsumesSharedHitCreditAndRespawnsWithoutEliminating() {
        start(Map.of(), false);
        match.tick(21);
        var source = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(red).withDirectEntity(red).build();
        assertThat(new EntityDamageByEntityEvent(red, blue, DamageCause.ENTITY_ATTACK, source, 3).callEvent()).isTrue();
        move(blue, blue.getLocation().subtract(0, 17, 0));
        assertThat(blue.getLocation()).isEqualTo(bridge.spawnPoint(blue));
        assertThat(match.session().alive()).hasSize(2);
        assertThat(match.session().participant(red.getUniqueId()).orElseThrow().stat("kills")).isEqualTo(1);
        move(blue, blue.getLocation().subtract(0, 17, 0));
        match.death(blue, DamageSource.builder(DamageType.OUT_OF_WORLD).build());
        assertThat(match.session().participant(red.getUniqueId()).orElseThrow().stat("kills")).isEqualTo(1);
        assertThat(match.session().participant(blue.getUniqueId()).orElseThrow().stat("deaths")).isEqualTo(3);
    }

    @Test void tiedRegulationStartsMaceOvertimeAndNextGoalWins() {
        start(Map.of("bridge.match-seconds", "1", "bridge.mutator", "mace"), false);
        match.tick(21);
        assertThat(red.getInventory().getItem(5)).isNull();
        match.tick(20);
        assertThat(core.status().results()).isEmpty();
        assertThat(red.getInventory().getItem(5).getType()).isEqualTo(Material.MACE);
        match.tick(21);
        move(blue, bridge.arena().goal(Side.RED));
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Birch");
    }

    @Test void expiryAwardsTheScoreLeaderAndDoesNotTieBreakWithKills() {
        start(Map.of("bridge.match-seconds", "1"), false);
        match.tick(21);
        move(red, bridge.arena().goal(Side.BLUE));
        match.tick(41);
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
    }

    @Test void overtimeExpiresWithAKillTiebreak() {
        start(Map.of("bridge.match-seconds", "1", "bridge.overtime-seconds", "1"), false);
        match.tick(21);
        bridge.creditKnockback(blue, red);
        move(red, red.getLocation().subtract(0, 17, 0));
        match.tick(61);
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Birch");
    }

    @Test void disconnectGraceKeepsTheMatchOpenUntilTeamForfeit() {
        start(Map.of("game.disconnect-grace-seconds", "2"), false);
        match.tick(21);
        ((org.mockbukkit.mockbukkit.entity.PlayerMock) blue).disconnect();
        match.tick(39);
        assertThat(core.status().results()).isEmpty();
        match.tick(1);
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
    }

    @Test void customHostCanStartAndCancelAndApplyAPlayerLayout() {
        start(Map.of("game.countdown-seconds", "2"), true);
        match.tick(50);
        assertThat(match.session().currentPhase().id()).isEqualTo("waiting");
        bridge.layout(red, "987654");
        bridge.start(blue);
        match.tick(1);
        assertThat(match.session().currentPhase().id()).isEqualTo("waiting");
        bridge.start(red);
        match.awaitPhase("countdown", 3);
        bridge.cancel(red);
        assertThat(match.session().currentPhase().id()).isEqualTo("waiting");
        bridge.start(red);
        match.awaitPhase("bridge", 50);
        assertThat(red.getInventory().getItem(8).getType()).isEqualTo(Material.IRON_SWORD);
    }

    @Test void fourPlayerTeamsFitTheirCagesAndWinTogether() {
        start(Map.of("game.mode", "fours", "bridge.goals-to-win", "1"), false, 8);
        assertThat(match.session().teams().teams()).hasSize(2).allSatisfy(team -> assertThat(team.members()).hasSize(4));
        assertThat(bridge.arena().world().getPlayers()).hasSize(8).allSatisfy(player ->
            assertThat(player.getLocation().clone().add(0, 1, 0).getBlock().getType()).isEqualTo(Material.AIR));
        match.tick(21);
        move(red, bridge.arena().goal(Side.BLUE));
        assertThat(core.status().results().getFirst().getWinnersList()).hasSize(4);
    }

    @Test void anArrowRegeneratesOnItsConfiguredCooldown() {
        start(Map.of("bridge.arrow-cooldown-seconds", "2"), false);
        match.tick(21);
        red.getInventory().remove(Material.ARROW);
        bridge.arrowFired(red);
        match.tick(39);
        assertThat(red.getInventory().contains(Material.ARROW)).isFalse();
        match.tick(1);
        assertThat(red.getInventory().contains(Material.ARROW)).isTrue();
    }

    private void start(Map<String, String> overrides, boolean custom) {
        start(overrides, custom, 2);
    }

    private void start(Map<String, String> overrides, boolean custom, int count) {
        paper.server().addSimpleWorld("lobby");
        var arena = paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var settings = new java.util.HashMap<>(Map.of("game.countdown-seconds", "0", "bridge.cage-seconds", "1",
                "bridge.mutator", "none"));
            settings.putAll(overrides);
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("bridge",
                custom ? ServerKind.SERVER_KIND_CUSTOM_GAME : ServerKind.SERVER_KIND_MINIGAME, count,
                Optional.empty(), settings), false);
            var rules = BridgeSettings.load(config, settings, count, custom, LocalDate.of(2026, 12, 1));
            var game = GameBootstrap.start(plugin,
                new GameDefinition("bridge", "The Bridge", rules.minimum(), rules.capacity(), BridgeSettings.MODES),
                Map.of(rules.mode(), "teams-" + rules.teamSize()),
                session -> {
                    bridge = new BridgeMatch(session, core, rules,
                        new BridgeArena(plugin, arena, rules.arena(), false), null, new BridgeKit(plugin, rules.kit()));
                    return bridge.waiting();
                });
            match = new MatchDriver(paper.server(), game);
        });
        red = match.join("Aster");
        blue = match.join("Birch");
        for (int i = 2; i < count; i++) match.join("Player" + i);
        if (custom) red.setOp(true);
        else match.awaitPhase("bridge", 50);
    }

    private static void move(Player player, org.bukkit.Location target) {
        new PlayerMoveEvent(player, player.getLocation(), target).callEvent();
    }

    private static boolean place(org.bukkit.block.Block block, Player player) {
        var previous = block.getState();
        block.setType(Material.RED_TERRACOTTA, false);
        var event = new BlockPlaceEvent(block, previous, block.getRelative(BlockFace.DOWN),
            ItemStack.of(Material.RED_TERRACOTTA), player, true, EquipmentSlot.HAND);
        event.callEvent();
        if (event.isCancelled()) previous.update(true, false);
        return event.isCancelled();
    }
}
