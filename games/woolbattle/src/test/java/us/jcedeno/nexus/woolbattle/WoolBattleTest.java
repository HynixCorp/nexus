package us.jcedeno.nexus.woolbattle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;

import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Player;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityKnockbackByEntityEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class WoolBattleTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final List<Player> players = new ArrayList<>();
    private Match battle;
    private MatchDriver driver;
    private FakeNexusApi api;
    private World world;

    @Test void eachFallSpendsOneLifeAndCreditDoesNotCarryToTheNextLife() {
        prepare(2, Map.of("woolbattle.lives", "3"));
        start();
        var attacker = players.get(0);
        var victim = players.get(1);
        hit(attacker, victim);
        assertThat(victim.getVelocity().lengthSquared()).isPositive();
        fall(victim);
        assertThat(battle.life(victim).remaining).isEqualTo(2);
        assertThat(victim.getLocation()).isEqualTo(battle.arena.spawn(battle.life(victim).side, 0));
        assertThat(driver.session().alive()).hasSize(2);
        assertThat(stat(attacker, "kills")).isEqualTo(1);
        fall(victim);
        assertThat(stat(attacker, "kills")).isEqualTo(1);
        assertThat(stat(victim, "deaths")).isEqualTo(2);
        assertThat(stat(victim, "lives_lost")).isEqualTo(2);
        hit(attacker, victim);
        fall(victim);
        assertThat(stat(attacker, "kills")).isEqualTo(2);
        assertThat(stat(victim, "deaths")).isEqualTo(3);
        assertThat(driver.session().spectators().isSpectator(victim)).isTrue();
    }

    @Test void aPartySharesAnIslandAndItsTeamStaysInUntilTheLastMemberFalls() {
        prepare(5, Map.of("woolbattle.lives", "1"));
        var leader = players.get(0);
        var partner = players.get(1);
        battle.assigned(new Arrival(leader.getUniqueId(), "ticket", "teams",
            List.of(leader.getUniqueId(), partner.getUniqueId()), 1));
        start();
        assertThat(driver.session().teams().teams()).hasSize(4);
        assertThat(battle.life(leader).side).isEqualTo(battle.life(partner).side);
        assertThat(battle.life(leader).seat).isNotEqualTo(battle.life(partner).seat);
        var alive = players.get(4);
        hit(leader, partner);
        fall(leader);
        fall(players.get(2));
        fall(players.get(3));
        assertThat(api.status().results()).isEmpty();
        assertThat(driver.session().alive()).extracting(p -> p.uuid()).containsExactlyInAnyOrder(partner.getUniqueId(), alive.getUniqueId());
        fall(partner);
        var result = api.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly(alive.getName());
        assertThat(stat(alive, "wins")).isEqualTo(1);
        assertThat(stat(leader, "kills")).isZero();
        assertThat(stat(leader, "losses")).isEqualTo(1);
        assertThat(stat(partner, "games_played")).isEqualTo(1);
    }

    @Test void wallHarvestNeedsTeamAndShearsAndPaysOnceUntilRegrowth() {
        prepare(2, Map.of("woolbattle.shearing.regrow-seconds", "1"));
        start();
        var owner = players.get(0);
        var opponent = players.get(1);
        var side = battle.life(owner).side;
        var wall = world.getBlockAt(27 * side.x, 81, 27 * side.z);
        wall.setType(side.wool);
        assertThat(new BlockBreakEvent(wall, opponent).callEvent()).isFalse();
        owner.getInventory().setHeldItemSlot(1);
        assertThat(new BlockBreakEvent(wall, owner).callEvent()).isFalse();
        owner.getInventory().setHeldItemSlot(0);
        var harvest = new BlockBreakEvent(wall, owner);
        assertThat(harvest.callEvent()).isTrue();
        assertThat(harvest.isDropItems()).isFalse();
        wall.setType(Material.AIR);
        assertThat(new BlockBreakEvent(wall, owner).callEvent()).isFalse();
        assertThat(stat(owner, "wool_sheared")).isEqualTo(4);
        assertThat(owner.getInventory().contains(side.wool, 4)).isTrue();
        driver.tick(19);
        assertThat(wall.getType()).isEqualTo(Material.AIR);
        driver.tick(1);
        assertThat(wall.getType()).isEqualTo(side.wool);
    }

    @Test void doubleJumpCooldownSurvivesALifeChange() {
        prepare(2, Map.of("woolbattle.perks.double-jump.cooldown-seconds", "1"));
        start();
        var player = players.getFirst();
        assertThat(new PlayerToggleFlightEvent(player, true).callEvent()).isFalse();
        assertThat(player.getVelocity().getY()).isPositive();
        long readyAt = battle.life(player).perkReady;
        fall(player);
        assertThat(player.getVelocity().getY()).isZero();
        assertThat(new PlayerToggleFlightEvent(player, true).callEvent()).isFalse();
        assertThat(player.getVelocity().getY()).isZero();
        driver.tick(readyAt - battle.tick());
        assertThat(new PlayerToggleFlightEvent(player, true).callEvent()).isFalse();
        assertThat(player.getVelocity().getY()).isPositive();
    }

    @Test @SuppressWarnings("removal")
    void windLauncherBoostsTheChargeAndRearmsOnlyAfterItsCooldown() {
        prepare(2, Map.of("woolbattle.perks.launcher.cooldown-seconds", "2"));
        var launcher = players.getFirst();
        var victim = players.get(1);
        battle.select(launcher, Perk.LAUNCHER);
        start();
        var charge = mock(WindCharge.class);
        when(charge.getShooter()).thenReturn(launcher);
        when(charge.getWorld()).thenReturn(world);
        when(charge.getVelocity()).thenAnswer(invocation -> new Vector(1, 0, 0));
        launcher.getInventory().remove(Material.WIND_CHARGE);
        assertThat(new ProjectileLaunchEvent(charge).callEvent()).isTrue();
        verify(charge).setVelocity(new Vector(1.5, 0, 0));
        assertThat(new ProjectileLaunchEvent(charge).callEvent()).isFalse();
        var force = new Vector(1, .5, 0);
        assertThat(new EntityKnockbackByEntityEvent(victim, charge, org.bukkit.event.entity.EntityKnockbackEvent.KnockbackCause.EXPLOSION, 1, force, force).callEvent()).isTrue();
        fall(victim);
        assertThat(stat(launcher, "kills")).isEqualTo(1);
        driver.tick(38);
        assertThat(launcher.getInventory().contains(Material.WIND_CHARGE)).isFalse();
        driver.tick(1);
        assertThat(launcher.getInventory().contains(Material.WIND_CHARGE)).isTrue();
    }

    @Test void grappleNeedsATerrainAnchorAndRefusesAnEarlyRecast() {
        prepare(2, Map.of("woolbattle.perks.grapple.cooldown-seconds", "1"));
        var player = players.getFirst();
        battle.select(player, Perk.GRAPPLE);
        start();
        var hook = mock(FishHook.class);
        when(hook.getShooter()).thenReturn(player);
        when(hook.getWorld()).thenReturn(world);
        when(hook.isValid()).thenReturn(true);
        var anchor = player.getLocation().getBlock().getRelative(3, 0, 0);
        anchor.setType(Material.STONE);
        assertThat(new PlayerFishEvent(player, null, hook, EquipmentSlot.HAND, PlayerFishEvent.State.FISHING).callEvent()).isTrue();
        assertThat(new ProjectileHitEvent(hook, null, anchor, BlockFace.UP).callEvent()).isTrue();
        assertThat(new PlayerFishEvent(player, null, hook, EquipmentSlot.HAND, PlayerFishEvent.State.REEL_IN).callEvent()).isFalse();
        assertThat(player.getVelocity().getX()).isPositive();
        verify(hook).remove();
        var recast = new PlayerFishEvent(player, null, hook, EquipmentSlot.HAND, PlayerFishEvent.State.FISHING);
        assertThat(recast.callEvent()).isFalse();
        driver.tick(20);
        assertThat(new PlayerFishEvent(player, null, hook, EquipmentSlot.HAND, PlayerFishEvent.State.FISHING).callEvent()).isTrue();
    }

    @Test void rescuePlatformExpiresAndCanOnlyBeUsedOncePerLife() {
        prepare(2, Map.of("woolbattle.perks.rescue.cooldown-seconds", "1", "woolbattle.perks.rescue.duration-seconds", "1"));
        var player = players.getFirst();
        battle.select(player, Perk.RESCUE);
        start();
        var above = new Location(world, 10.5, 75, 10.5);
        player.teleport(above);
        rescue(player);
        var platform = above.clone().subtract(0, 1, 0).getBlock();
        assertThat(platform.getType()).isEqualTo(battle.life(player).side.wool);
        assertThat(battle.life(player).rescueUsed).isTrue();
        assertThat(new BlockBreakEvent(platform, player).callEvent()).isFalse();
        driver.tick(20);
        assertThat(platform.getType().isAir()).isTrue();
        rescue(player);
        assertThat(platform.getType().isAir()).isTrue();
        fall(player);
        assertThat(battle.life(player).rescueUsed).isFalse();
    }

    private void rescue(Player player) {
        new PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, ItemStack.of(Material.FEATHER), null,
            BlockFace.UP, EquipmentSlot.HAND).callEvent();
    }

    @Test void simultaneousFinalFallsDrawAndLateJoinersRemainSpectators() {
        prepare(2, Map.of("woolbattle.lives", "1"));
        start();
        var spectator = driver.join("Watcher");
        assertThat(driver.session().spectators().isSpectator(spectator)).isTrue();
        players.forEach(p -> p.teleport(p.getLocation().subtract(0, 30, 0)));
        driver.tick(1);
        var result = api.status().results().getFirst();
        assertThat(result.getParticipantsList()).hasSize(2);
        assertThat(result.getWinnersList()).isEmpty();
        assertThat(stat(players.getFirst(), "losses")).isZero();
    }

    private void prepare(int count, Map<String, String> overrides) {
        paper.server().addSimpleWorld("lobby");
        world = paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            var settings = new HashMap<>(Map.of("game.countdown-seconds", "0", "game.min-players", "2",
                "woolbattle.spawn-protection-seconds", "0"));
            settings.putAll(overrides);
            plugin.getConfig().addDefaults(MatchDriver.yaml(getClass(), "config.yml"));
            api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("woolbattle",
                ServerKind.SERVER_KIND_MINIGAME, count, Optional.empty(), settings), false);
            var rules = Rules.load(new GameSettings(settings, plugin.getConfig()), count, false);
            var game = GameBootstrap.start(plugin, new GameDefinition("woolbattle", "Wool Battle", 2, count, List.of("teams")),
                Map.of("teams", "teams-4"), session -> {
                    battle = new Match(session, api, rules, new Arena(world, rules.layout()), false);
                    paper.server().getPluginManager().registerEvents(battle.events, plugin);
                    return battle.waiting();
                });
            driver = new MatchDriver(paper.server(), game);
        });
        for (int i = 0; i < count; i++) players.add(driver.join("Player" + i));
    }

    private void start() { driver.awaitPhase("woolbattle", 50); }

    @SuppressWarnings("removal")
    private void hit(Player attacker, Player victim) {
        attacker.getInventory().setHeldItemSlot(1);
        var damage = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(attacker).withDirectEntity(attacker).build();
        assertThat(new EntityDamageByEntityEvent(attacker, victim, DamageCause.ENTITY_ATTACK, damage, 3).callEvent()).isFalse();
        driver.tick(battle.rules.stickTicks());
    }

    private void fall(Player player) {
        player.teleport(player.getLocation().subtract(0, 30, 0));
        driver.tick(1);
    }

    private long stat(Player player, String key) {
        return driver.session().participant(player.getUniqueId()).orElseThrow().stat(key);
    }
}
