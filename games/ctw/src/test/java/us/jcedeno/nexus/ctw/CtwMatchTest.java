package us.jcedeno.nexus.ctw;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class CtwMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private CtwMatch ctw;
    private MatchDriver driver;
    private Player west, east;

    @Test void onlyEnemyWoolCanBeStolenAndPlacedInItsMatchingFriendlySocket() {
        start(Map.of());
        touch(west, Side.WEST, 0);
        assertThat(west.isGlowing()).isFalse();
        touch(west, Side.EAST, 0);
        assertThat(west.isGlowing()).isTrue();
        touch(west, Side.EAST, 1);
        assertThat(ctw.arena.home(Side.EAST, 1).getType()).isEqualTo(Material.CYAN_WOOL);
        assertThat(place(west, Material.BLUE_WOOL, ctw.arena.target(Side.EAST, 0))).isFalse();
        assertThat(place(west, Material.BLUE_WOOL, ctw.arena.target(Side.WEST, 1))).isFalse();
        assertThat(place(west, Material.CYAN_WOOL, ctw.arena.target(Side.WEST, 0))).isFalse();
        assertThat(place(west, Material.BLUE_WOOL, ctw.arena.target(Side.WEST, 0))).isTrue();
        assertThat(west.isGlowing()).isFalse();
        assertThat(core.status().results()).isEmpty();
        assertThat(new BlockBreakEvent(ctw.arena.target(Side.WEST, 0), east).callEvent()).isFalse();
        touch(west, Side.EAST, 1);
        assertThat(place(west, Material.CYAN_WOOL, ctw.arena.target(Side.WEST, 1))).isTrue();
        var result = core.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("West");
        assertThat(result.getStatsOrThrow(west.getUniqueId().toString()).getDeltasMap())
            .containsEntry("games_played", 1L).containsEntry("wins", 1L)
            .containsEntry("wools_picked_up", 2L).containsEntry("wools_captured", 2L);
        assertThat(result.getStatsOrThrow(east.getUniqueId().toString()).getDeltasMap()).containsEntry("losses", 1L);
    }

    @Test void aDroppedColourCanBeRecoveredByARaiderReturnedByADefenderOrTimeOut() {
        start(Map.of("ctw.return-seconds", "1"));
        touch(west, Side.EAST, 0);
        var w = ctw.objectives.carried(west);
        ctw.release(west);
        assertThat(west.isGlowing()).isFalse();
        assertThat(w.drop).isNotNull();
        new EntityPickupItemEvent(west, w.drop, 0).callEvent();
        assertThat(ctw.objectives.carried(west)).isSameAs(w);
        ctw.release(west);
        new EntityPickupItemEvent(east, w.drop, 0).callEvent();
        assertThat(w.atHome()).isTrue();
        touch(west, Side.EAST, 0);
        ctw.release(west);
        driver.tick(20);
        assertThat(w.atHome()).isTrue();
        assertThat(ctw.arena.home(Side.EAST, 0).getType()).isEqualTo(Material.BLUE_WOOL);
    }

    @Test void protectedSpawnBlocksCombatAndConstructionAndKitBlocksAreBreakableInTheField() {
        start(Map.of());
        assertThat(hit(east, west)).isFalse();
        west.teleport(ctw.arena.overlook());
        assertThat(hit(east, west)).isFalse();
        east.teleport(ctw.arena.overlook());
        assertThat(hit(east, west)).isTrue();
        assertThat(place(west, Side.WEST.blocks, ctw.arena.spawn(Side.WEST).getBlock())).isFalse();
        assertThat(place(west, Side.WEST.blocks, ctw.arena.world.getBlockAt(0, 95, 4))).isFalse();
        Block field = ctw.arena.world.getBlockAt(1, 73, 1);
        assertThat(place(west, Side.WEST.blocks, field)).isTrue();
        assertThat(new BlockBreakEvent(field, east).callEvent()).isTrue();
    }

    @Test void carrierDeathRespawnsAfterDelayAndKillBreaksAScoreTie() {
        start(Map.of("ctw.classic.seconds", "3", "ctw.respawn-seconds", "1"));
        touch(west, Side.EAST, 0);
        east.teleport(ctw.arena.overlook());
        assertThat(hit(east, west)).isTrue();
        ctw.moved(west, west.getLocation().subtract(0, 20, 0));
        assertThat(west.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        driver.tick(19);
        assertThat(ctw.active(west)).isFalse();
        driver.tick(1);
        assertThat(ctw.active(west)).isTrue();
        assertThat(west.getLocation()).isEqualTo(ctw.arena.spawn(Side.WEST));
        driver.tick(40);
        var result = core.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("East");
        assertThat(result.getStatsOrThrow(east.getUniqueId().toString()).getDeltasMap())
            .containsEntry("carrier_kills", 1L).containsEntry("kills", 1L);
        assertThat(result.getStatsOrThrow(west.getUniqueId().toString()).getDeltasMap()).containsEntry("deaths", 1L);
    }

    @Test void leadingCaptureCountBeatsKillsAtTimeout() {
        start(Map.of("ctw.classic.seconds", "1"));
        touch(west, Side.EAST, 0);
        assertThat(place(west, Material.BLUE_WOOL, ctw.arena.target(Side.WEST, 0))).isTrue();
        ctw.session.stat(east.getUniqueId(), "kills", 3);
        driver.tick(20);
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("West");
    }

    @Test void equalScoresAndKillsEndInADraw() {
        start(Map.of("ctw.blitz.seconds", "1", "game.mode", "blitz"));
        assertThat(ctw.objectives.all).hasSize(2);
        driver.tick(20);
        assertThat(core.status().results().getFirst().getWinnersList()).isEmpty();
    }

    @Test void authorizedHostControlsCountdownAndLateEntrantsSpectate() {
        start(Map.of("game.countdown-seconds", "2"), true);
        driver.tick(65);
        assertThat(ctw.live()).isFalse();
        assertThat(ctw.hostAction(east, "start")).isZero();
        assertThat(ctw.hostAction(west, "start")).isOne();
        driver.awaitPhase("countdown", 3);
        assertThat(ctw.hostAction(west, "cancel")).isOne();
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        assertThat(ctw.hostAction(west, "start")).isOne();
        driver.awaitPhase("ctw", 60);
        var spectator = driver.join("Visitor");
        assertThat(ctw.active(spectator)).isFalse();
        assertThat(spectator.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        assertThat(spectator.getWorld()).isEqualTo(ctw.arena.world);
    }

    @Test void queueTicketRecipientsPlayOnTheSameSide() {
        start(Map.of(), true);
        var third = driver.join("Third");
        var fourth = driver.join("Fourth");
        var party = java.util.List.of(west.getUniqueId(), fourth.getUniqueId());
        for (var recipient : party) ctw.teams.assigned(new us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival(
            recipient, "queue-ticket", "classic", party, 1));
        assertThat(ctw.hostAction(west, "start")).isOne();
        driver.awaitPhase("ctw", 10);
        assertThat(ctw.side(fourth)).isEqualTo(ctw.side(west));
        assertThat(ctw.side(third)).isEqualTo(ctw.side(east));
        assertThat(ctw.side(west)).isNotEqualTo(ctw.side(east));
    }

    private void start(Map<String, String> overrides) { start(overrides, false); }

    private void start(Map<String, String> overrides, boolean custom) {
        paper.server().addSimpleWorld("lobby");
        var world = paper.server().addSimpleWorld("strands");
        paper.enable(plugin -> {
            var yaml = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(yaml);
            var settings = new HashMap<>(overrides);
            settings.putIfAbsent("game.countdown-seconds", "0");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("ctw",
                custom ? ServerKind.SERVER_KIND_CUSTOM_GAME : ServerKind.SERVER_KIND_MINIGAME, 16,
                Optional.empty(), settings), false);
            var config = new GameSettings(settings, yaml);
            var rules = Rules.load(config, 16);
            var session = GameBootstrap.start(plugin, new GameDefinition("ctw", "CTW", 2, 16, Rules.MODES),
                Map.of(rules.mode(), "teams-8"), game -> {
                    ctw = new CtwMatch(game, core, rules, new Arena(plugin, world, rules), new Kits(plugin, config, rules));
                    return ctw.waiting();
                });
            driver = new MatchDriver(paper.server(), session);
        });
        west = driver.join("West");
        east = driver.join("East");
        if (custom) west.setOp(true);
        else driver.awaitPhase("ctw", 50);
    }

    private void touch(Player p, Side owner, int index) {
        Block home = ctw.arena.home(owner, index);
        p.teleport(home.getRelative(BlockFace.NORTH).getLocation());
        new PlayerInteractEvent(p, Action.LEFT_CLICK_BLOCK, null, home, BlockFace.NORTH, EquipmentSlot.HAND).callEvent();
    }

    private boolean place(Player player, Material type, Block b) {
        var previous = b.getState();
        b.setType(type, false);
        player.getInventory().setHeldItemSlot(Objectives.SLOT);
        var e = new BlockPlaceEvent(b, previous, b.getRelative(BlockFace.DOWN), ItemStack.of(type), player, true, EquipmentSlot.HAND);
        if (e.callEvent()) return true;
        previous.update(true, false);
        return false;
    }

    @SuppressWarnings("removal")
    private static boolean hit(Player attacker, Player victim) {
        var source = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(attacker).withDirectEntity(attacker).build();
        return new EntityDamageByEntityEvent(attacker, victim, DamageCause.ENTITY_ATTACK, source, 3).callEvent();
    }
}
