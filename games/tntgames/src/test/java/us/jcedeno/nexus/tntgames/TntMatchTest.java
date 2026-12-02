package us.jcedeno.nexus.tntgames;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Snowball;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class TntMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private MatchDriver driver;
    private TntMatch match;

    @Test void floorsVanishAtTheirDeadlineAndPlacementsFollowEliminationCohorts() {
        var players = start(TntMode.TNT_RUN, 4, Map.of("run.vanish-ticks", "5", "arena.layer-gap", "7"));
        var first = players.getFirst();
        Location start = first.getLocation();
        var upper = start.clone().subtract(0, 1, 0).getBlock();
        var lower = upper.getRelative(0, -7, 0);
        driver.tick(5);
        assertThat(upper.getType()).isNotEqualTo(Material.AIR);
        driver.tick(1);
        assertThat(upper.getType()).isEqualTo(Material.AIR);
        first.teleport(start.clone().subtract(0, 7, 0));
        driver.tick(6);
        assertThat(lower.getType()).isEqualTo(Material.AIR);

        drop(first);
        driver.tick(1);
        drop(players.get(1));
        drop(players.get(2));
        driver.awaitPhase("ending", 2);

        var result = result();
        assertThat(result.getMode()).isEqualTo("tntrun");
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Player4");
        assertThat(stats(result, first)).containsEntry("games_played", 1L).containsEntry("tntrun_games_played", 1L)
            .containsEntry("deaths", 1L).containsEntry("tntrun_deaths", 1L).containsEntry("tntrun_placement", 4L)
            .containsEntry("tntrun_blocks_broken", 2L);
        assertThat(stats(result, players.get(1))).containsEntry("tntrun_placement", 2L);
        assertThat(stats(result, players.get(2))).containsEntry("tntrun_placement", 2L);
        assertThat(stats(result, players.get(3))).containsEntry("wins", 1L).containsEntry("tntrun_wins", 1L)
            .containsEntry("tntrun_placement", 1L);
    }

    @Test void tagHitsTransferTheBombAndTheFloorResetsBeforeTheNextRound() {
        var players = start(TntMode.TNT_TAG, 3, Map.of("tag.round-ticks", "40", "tag.reset-ticks", "2"));
        var tagged = players.stream().filter(TntMatchTest::wearsTnt).findFirst().orElseThrow();
        var target = players.stream().filter(p -> !wearsTnt(p)).findFirst().orElseThrow();
        var tile = new FloorArena.Tile(0, target.getLocation().getBlockY() - 1, 0);
        var block = match.arena.world().getBlockAt(tile.x(), tile.y(), tile.z());
        var original = block.getType();
        match.breakFloor(tile, tagged.getUniqueId());
        hit(tagged, target);
        assertThat(wearsTnt(tagged)).isFalse();
        assertThat(wearsTnt(target)).isTrue();
        assertThat(target.getWalkSpeed()).isGreaterThan(tagged.getWalkSpeed());
        hit(target, tagged);
        assertThat(wearsTnt(target)).isTrue();

        driver.tick(40);
        assertThat(participant(target).state()).isEqualTo(Participant.State.ELIMINATED);
        assertThat(match.session.spectators().isSpectator(target)).isTrue();
        assertThat(block.getType()).isEqualTo(Material.AIR);
        driver.tick(2);
        assertThat(block.getType()).isEqualTo(original);
        assertThat(players.stream().filter(TntMatchTest::wearsTnt)).hasSize(1);
        driver.awaitPhase("ending", 41);

        var result = result();
        assertThat(result.getWinnersCount()).isEqualTo(1);
        assertThat(stats(result, tagged)).containsEntry("tnttag_tags", 1L);
        assertThat(stats(result, target)).containsEntry("tnttag_placement", 3L).containsEntry("tnttag_deaths", 1L);
    }

    @Test void campingBreaksTheSupportingSnowButMovementBuysMoreTime() {
        var players = start(TntMode.SPLEEF, 2, Map.of("anti-camp-ticks", "20", "spleef.powder-snow-percent", "0"));
        var idle = players.getFirst();
        var moving = players.getLast();
        var idleTile = idle.getLocation().subtract(0, 1, 0).getBlock();
        driver.tick(11);
        moving.teleport(moving.getLocation().subtract(2, 0, 0));
        var movedTile = moving.getLocation().subtract(0, 1, 0).getBlock();
        driver.tick(9);
        assertThat(idleTile.getType()).isEqualTo(Material.AIR);
        assertThat(movedTile.getType()).isEqualTo(Material.SNOW_BLOCK);
        assertThat(participant(idle).stat("spleef_blocks_broken")).isEqualTo(1);
    }

    @Test void shovelBreaksSnowInstantlyAndReloadsKnockbackSnowballs() {
        var players = start(TntMode.SPLEEF, 2, Map.of("spleef.powder-snow-percent", "0"));
        var shoveler = players.getFirst();
        var target = players.getLast();
        var snow = shoveler.getLocation().subtract(0, 1, 0).getBlock();
        var shovel = shoveler.getInventory().getItemInMainHand();
        var damage = new BlockDamageEvent(shoveler, snow, BlockFace.UP, shovel, false);
        assertThat(damage.callEvent()).isTrue();
        assertThat(damage.getInstaBreak()).isTrue();
        assertThat(new BlockBreakEvent(snow, shoveler).callEvent()).isFalse();
        assertThat(snow.getType()).isEqualTo(Material.AIR);
        assertThat(shoveler.getInventory().getItem(1).getAmount()).isEqualTo(5);
        var snowball = mock(Snowball.class);
        when(snowball.getWorld()).thenReturn(shoveler.getWorld());
        when(snowball.getShooter()).thenReturn(shoveler);
        assertThat(new ProjectileLaunchEvent(snowball).callEvent()).isTrue();
        assertThat(new ProjectileHitEvent(snowball, target, null, null).callEvent()).isFalse();
        assertThat(target.getVelocity().getX()).isPositive();
    }

    @Test void windBoostAffectsOnlyItsUserAndConsumesOneCharge() {
        var players = start(TntMode.TNT_RUN, 2, Map.of("powers.wind-charge.uses", "2"));
        var runner = players.getFirst();
        var other = players.getLast();
        var before = other.getVelocity();
        var charge = runner.getInventory().getItem(1);
        new PlayerInteractEvent(runner, Action.RIGHT_CLICK_AIR, charge, null, null, EquipmentSlot.HAND).callEvent();
        assertThat(runner.getVelocity().getY()).isPositive();
        assertThat(other.getVelocity()).isEqualTo(before);
        assertThat(runner.getInventory().getItem(1).getAmount()).isEqualTo(1);
        new PlayerInteractEvent(runner, Action.RIGHT_CLICK_AIR, charge, null, null, EquipmentSlot.HAND).callEvent();
        assertThat(runner.getInventory().getItem(1).getAmount()).isEqualTo(1);
        assertThat(participant(runner).stat("tntrun_powerups_used")).isEqualTo(1);
    }

    @Test void pvpRunUsesKnockbackAndConsumesALifeBeforeElimination() {
        var players = start(TntMode.PVP_RUN, 2, Map.of("pvprun.lives", "2"));
        var fighter = players.getFirst();
        var target = players.getLast();
        hit(fighter, target);
        assertThat(target.getVelocity().length()).isPositive();
        drop(target);
        driver.tick(1);
        assertThat(participant(target).state()).isEqualTo(Participant.State.ALIVE);
        assertThat(target.getY()).isGreaterThan(match.arena.voidY());
        assertThat(participant(target).stat("deaths")).isEqualTo(1);
        assertThat(participant(fighter).stat("kills")).isEqualTo(1);
        drop(target);
        driver.awaitPhase("ending", 2);
        assertThat(stats(result(), target)).containsEntry("pvprun_deaths", 2L);
        assertThat(stats(result(), fighter)).containsEntry("pvprun_kills", 1L);
    }

    @ParameterizedTest
    @CsvSource({"BOW_SPLEEF, Arrow", "SPLEGG, Egg"})
    void acceptedProjectilesBreakOnlyArenaFloorTiles(TntMode mode, String type) {
        var players = start(mode, 2, Map.of());
        var shooter = players.getFirst();
        var world = match.arena.world();
        var floor = world.getBlockAt(0, shooter.getLocation().getBlockY() - 1, 0);
        Projectile projectile = type.equals("Arrow") ? mock(Arrow.class) : mock(Egg.class);
        when(projectile.getWorld()).thenReturn(world);
        when(projectile.getShooter()).thenReturn(shooter);
        assertThat(new ProjectileLaunchEvent(projectile).callEvent()).isTrue();
        assertThat(new ProjectileHitEvent(projectile, null, floor, null).callEvent()).isFalse();
        assertThat(floor.getType()).isEqualTo(Material.AIR);
        assertThat(participant(shooter).stat(mode.id + "_blocks_broken")).isEqualTo(1);
        var staging = match.arena.overlook().subtract(0, 1, 0).getBlock();
        assertThat(new ProjectileLaunchEvent(projectile).callEvent()).isTrue();
        assertThat(new ProjectileHitEvent(projectile, null, staging, null).callEvent()).isFalse();
        assertThat(staging.getType()).isEqualTo(Material.TINTED_GLASS);
    }

    private List<Player> start(TntMode mode, int players, Map<String, String> options) {
        paper.server().addSimpleWorld("lobby");
        var arenaWorld = paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            Map<String, String> overrides = new HashMap<>(Map.of("game.mode", mode.id, "game.min-players",
                Integer.toString(players), "game.countdown-seconds", "0", "tntgames.arena.radius", "5", "tntgames.seed", "17"));
            options.forEach((key, value) -> overrides.put("tntgames." + key, value));
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("tntgames", ServerKind.SERVER_KIND_MINIGAME,
                players, Optional.empty(), overrides), false);
            var settings = TntSettings.load(new GameSettings(overrides, config));
            var session = GameBootstrap.start(plugin, new GameDefinition("tntgames", "TNT Games", 2, players, TntMode.ids()),
                game -> {
                    match = new TntMatch(game, core, settings, new FloorArena(plugin, arenaWorld, settings, players));
                    paper.server().getPluginManager().registerEvents(new TntActions(match), plugin);
                    return match.waiting();
                });
            driver = new MatchDriver(paper.server(), session);
        });
        List<Player> joined = java.util.stream.IntStream.rangeClosed(1, players)
            .mapToObj(i -> (Player) driver.join("Player" + i)).toList();
        driver.awaitPhase("playing", 40);
        return joined;
    }

    private void drop(Player player) {
        var location = player.getLocation();
        location.setY(match.arena.voidY() - 1);
        player.teleport(location);
    }

    @SuppressWarnings("removal") // Construct the synthetic damage event with a Paper damage source.

    private void hit(Player attacker, Player target) {
        var source = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(attacker).withDirectEntity(attacker).build();
        var event = new EntityDamageByEntityEvent(attacker, target, EntityDamageEvent.DamageCause.ENTITY_ATTACK, source, 1);
        assertThat(event.callEvent()).isFalse();
    }

    private static boolean wearsTnt(Player player) {
        var helmet = player.getInventory().getHelmet();
        return helmet != null && helmet.getType() == Material.TNT;
    }

    private Participant participant(Player player) {
        return driver.session().participant(player.getUniqueId()).orElseThrow();
    }

    private MatchResult result() {
        assertThat(core.status().results()).hasSize(1);
        return core.status().results().getFirst();
    }

    private static Map<String, Long> stats(MatchResult result, Player player) {
        return result.getStatsOrThrow(player.getUniqueId().toString()).getDeltasMap();
    }
}
