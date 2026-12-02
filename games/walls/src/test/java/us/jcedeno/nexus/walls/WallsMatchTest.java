package us.jcedeno.nexus.walls;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Material;
import java.util.UUID;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.potion.PotionEffectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class WallsMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private WallsMatch walls;
    private MatchDriver driver;
    private FakeNexusApi core;
    private Player ember, tide;

    private void lobby(String mode, Map<String,String> extra) {
        UUID owner = UUID.randomUUID();
        var settings = new HashMap<>(Map.of("game.mode", mode, "walls.arena-radius", "24", "walls.prep-seconds", "1",
            "game.countdown-seconds","0", "game.min-players","2", "walls.drop-columns-per-tick","40"));
        settings.putAll(extra);
        paper.server().addSimpleWorld("lobby");
        var world = paper.server().addSimpleWorld("basin");
        paper.enable(plugin -> {
            var yaml = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(yaml);
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("walls", ServerKind.SERVER_KIND_CUSTOM_GAME,
                40, Optional.of(owner.toString()), settings), false);
            var rules = Rules.load(yaml, settings, 40, true);
            var session = GameBootstrap.start(plugin, new GameDefinition("walls", "Walls", rules.minimum(), rules.capacity(), Rules.MODES),
                Map.of(rules.mode(), "teams-" + rules.teamSize()), game -> {
                    walls = new WallsMatch(game, rules, new Basin(world, rules), () -> true);
                    return walls.waiting();
                });
            driver = new MatchDriver(paper.server(), session);
        });
        var host = new PlayerMock(paper.server(), "Aster", owner);
        paper.server().addPlayer(host);
        ember = host;
        tide = driver.join("Birch");
        ember.setOp(false);
    }

    private void start() {
        walls.control(ember, true);
        driver.awaitPhase("walls", 20);
    }

    @SuppressWarnings("removal")
    private boolean hit(Player attacker, Player victim) {
        var damage = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(attacker).withDirectEntity(attacker).build();
        return new EntityDamageByEntityEvent(attacker, victim, DamageCause.ENTITY_ATTACK, damage, 2).callEvent();
    }
    private void die(Player p) { driver.death(p, DamageSource.builder(DamageType.GENERIC).build()); }
    private long stat(Player p, String key) { return driver.session().participant(p.getUniqueId()).orElseThrow().stat(key); }

    @Test void classicDropsTheDividerBeforeCombatAndShrinksTowardsMid() {
        lobby("classic", Map.of("walls.border-seconds", "2"));
        start();
        var divider = walls.basin.world.getBlockAt(0, 69, 2);
        divider.setType(Material.REINFORCED_DEEPSLATE);
        assertThat(ember.getInventory().isEmpty()).isTrue();
        driver.tick(19);
        assertThat(new BlockBreakEvent(divider, ember).callEvent()).isFalse();
        assertThat(new PlayerMoveEvent(ember, ember.getLocation(), tide.getLocation()).callEvent()).isFalse();
        assertThat(hit(ember, tide)).isFalse();
        assertThat(divider.getType()).isEqualTo(Material.REINFORCED_DEEPSLATE);
        driver.tick(3);
        assertThat(walls.combat).isTrue();
        assertThat(divider.getType()).isEqualTo(Material.AIR);
        assertThat(hit(ember, tide)).isTrue();
        driver.tick(20);
        assertThat(walls.basin.world.getWorldBorder().getSize()).isEqualTo(29);
        driver.tick(20);
        assertThat(walls.basin.world.getWorldBorder().getSize()).isEqualTo(9);
        die(tide);
        driver.tick(1);
        var result = core.status().results().getFirst();
        assertThat(result.getWinners(0).getName()).isEqualTo("Aster");
        assertThat(result.getStatsOrThrow(ember.getUniqueId().toString()).getDeltasMap())
            .containsEntry("wins", 1L).containsEntry("kills", 1L).containsEntry("final_kills", 1L);
        assertThat(stat(tide, "losses")).isEqualTo(1);
    }

    @Test void onlyEnemyBreaksTheCoreAndALifeAlreadyEarnedStillRespawns() {
        lobby("classes", Map.of());
        start();
        var enemy = walls.basin.core(1);
        new BlockBreakEvent(enemy, ember).callEvent();
        assertThat(walls.core(enemy)).isEqualTo(1);
        driver.tick(22);
        hit(ember, tide);
        die(tide);
        assertThat(walls.recalling).contains(tide.getUniqueId());
        new BlockBreakEvent(enemy, tide).callEvent();
        assertThat(enemy.getType()).isEqualTo(walls.rules.core());
        new BlockBreakEvent(enemy, ember).callEvent();
        assertThat(enemy.getType()).isEqualTo(Material.AIR);
        walls.respawned(tide);
        assertThat(walls.fighter(tide)).isTrue();
        hit(ember, tide);
        die(tide);
        driver.tick(1);
        var result = core.status().results().getFirst();
        assertThat(result.getStatsOrThrow(ember.getUniqueId().toString()).getDeltasMap()).containsEntry("kills", 2L)
            .containsEntry("cores_destroyed", 1L).containsEntry("final_kills", 1L).containsEntry("games_played", 1L);
        assertThat(stat(tide, "deaths")).isEqualTo(2);
    }

    @Test void borderConsumesCoresAndLateArrivalsNeverEnterTheResult() {
        lobby("classes", Map.of("walls.border-seconds", "1"));
        start();
        Player guest = driver.join("Late");
        assertThat(walls.fighter(guest)).isFalse();
        driver.tick(42);
        assertThat(walls.basin.core(1).getType()).isEqualTo(Material.AIR);
        die(tide);
        driver.tick(1);
        var result = core.status().results().getFirst();
        assertThat(result.getParticipantsCount()).isEqualTo(2);
        assertThat(result.getWinners(0).getName()).isEqualTo(ember.getName());
        assertThat(stat(ember, "cores_destroyed")).isZero();
    }

    @Test void hostCanCancelAndPartiesStayTogether() {
        lobby("classes", Map.of("game.countdown-seconds", "1"));
        var ally = driver.join("Cedar");
        walls.tickets.put(ember.getUniqueId(), "party/1");
        walls.tickets.put(ally.getUniqueId(), "party/1");
        walls.control(tide, true);
        driver.tick(10);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        walls.control(ember, true);
        driver.awaitPhase("countdown", 12);
        walls.control(ember, false);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        walls.control(ember, true);
        driver.awaitPhase("walls", 40);
        assertThat(walls.side(ember)).isEqualTo(walls.side(ally)).isNotEqualTo(walls.side(tide));
    }

    @Test void scoutAndEngineerHaveIndependentCooldownsAndBatchLimits() {
        lobby("classes", Map.of("walls.class.slipstream.cooldown-seconds","2","walls.class.kilnhand.interval-seconds","1"));
        walls.abilities.select(tide, Abilities.Role.KILNHAND);
        start();
        walls.abilities.activate(ember);
        walls.abilities.activate(ember);
        assertThat(stat(ember, "slipstream_activations")).isEqualTo(1);
        assertThat(ember.getInventory().contains(Material.WIND_CHARGE)).isTrue();
        assertThat(walls.abilities.role(tide)).isEqualTo(Abilities.Role.KILNHAND);
        assertThat(walls.fighter(tide)).isTrue();
        var store = walls.basin.barrel(walls.side(tide));
        assertThat(store.getType()).isEqualTo(Material.BARREL);
        assertThat(store.getRelative(0, 0, 1).getType()).isEqualTo(Material.CRAFTER);
        assertThat(store.getState()).isInstanceOf(org.bukkit.block.Barrel.class);
        walls.abilities.activate(tide);
        assertThat(stat(tide, "supplies_produced")).isOne();
        driver.tick(39);
        assertThat(stat(tide, "supplies_produced")).isEqualTo(2);
        walls.abilities.activate(ember);
        assertThat(stat(ember, "slipstream_activations")).isEqualTo(1);
        driver.tick(1);
        walls.abilities.activate(ember);
        assertThat(stat(ember, "slipstream_activations")).isEqualTo(2);
        driver.tick(40);
        assertThat(stat(tide, "supplies_produced")).isEqualTo(3);
    }

    @Test void rangerLoadsACrossbowAndBruiserGuardsWithAMace() {
        lobby("classes", Map.of());
        walls.abilities.select(ember, Abilities.Role.REEDWATCH);
        walls.abilities.select(tide, Abilities.Role.BELLFORGE);
        start();
        walls.abilities.activate(ember);
        assertThat(((CrossbowMeta)ember.getInventory().getItemInMainHand().getItemMeta()).hasChargedProjectiles()).isTrue();
        walls.abilities.activate(tide);
        assertThat(tide.hasPotionEffect(PotionEffectType.RESISTANCE)).isTrue();
    }

    @Test void healerRestoresOnlyNearbyAllies() {
        lobby("classes", Map.of());
        var ally = driver.join("Cedar");
        walls.tickets.put(ember.getUniqueId(), "party/1");
        walls.tickets.put(ally.getUniqueId(), "party/1");
        walls.abilities.select(ember, Abilities.Role.DEWKEEPER);
        start();
        driver.tick(22);
        tide.teleport(ember.getLocation());
        ally.setHealth(10);
        tide.setHealth(10);
        walls.abilities.activate(ember);
        assertThat(ally.getHealth()).isEqualTo(15);
        assertThat(tide.getHealth()).isEqualTo(10);
    }
}
