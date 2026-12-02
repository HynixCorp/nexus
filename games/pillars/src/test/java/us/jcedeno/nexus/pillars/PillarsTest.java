package us.jcedeno.nexus.pillars;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.stream.IntStream;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.*;

class PillarsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private FakeNexusApi core;
    private PillarsMatch match;
    private MatchDriver driver;
    private Player a, b;
    private DropAlerts alerts;

    @Test void blockDrawsReplayTheSeedAndRespectWeights() {
        var yaml = MatchDriver.yaml(getClass(), "config.yml");
        var pool = new ItemPool(yaml.getConfigurationSection("pillars.items"));
        var first = new Random(17);
        var second = new Random(17);
        var draws = IntStream.range(0, 500).mapToObj(i -> pool.draw(first, true).getType()).toList();
        assertThat(draws).isEqualTo(IntStream.range(0, 500).mapToObj(i -> pool.draw(second, true).getType()).toList());
        assertThat(draws).containsOnly(Material.STONE, Material.ORANGE_CONCRETE);
        assertThat(draws.stream().filter(Material.STONE::equals).count()).isBetween(365L, 435L);
        assertThat(draws.subList(0, 2)).containsExactly(Material.ORANGE_CONCRETE, Material.STONE);
    }

    @Test void doubleItemsPaysTwoDrawsOnEachBoundaryAndStopsForSpectators() {
        start("double-items", false, 3);
        driver.tick(3);
        assertThat(stat(a, "items_received")).isZero();
        driver.tick(1);
        assertThat(stat(a, "items_received")).isEqualTo(2);
        match.session.recordKnockback(b, a);
        fall(a);
        driver.tick(4);
        assertThat(a.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        assertThat(stat(a, "items_received")).isEqualTo(2);
        assertThat(stat(b, "items_received")).isEqualTo(4);
        assertThat(stat(b, "kills")).isOne();
        assertThat(stat(b, "void_kills")).isOne();
        assertThat(stat(a, "deaths")).isOne();
        assertThat(core.status().results()).isEmpty();
        fall(paper.server().getPlayerExact("Third"));
        driver.tick(1);
        var report = core.status().results().getFirst();
        assertThat(report.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Birch");
        assertThat(report.getStatsOrThrow(b.getUniqueId().toString()).getDeltasMap())
            .containsEntry("games_played", 1L).containsEntry("wins", 1L);
    }

    @Test void simultaneousVoidLossesDrawBeforeDelivery() {
        start("classic", false, 2);
        driver.tick(3);
        fall(a);
        fall(b);
        driver.tick(1);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).isEmpty();
            assertThat(result.getStatsOrThrow(b.getUniqueId().toString()).getDeltasMap())
                .containsEntry("deaths", 1L).doesNotContainKey("items_received");
        });
    }

    @Test void onlyBlocksRunsWithTheConfiguredRosterAndSeed() {
        start("only-blocks", false, 2);
        driver.tick(4);
        assertThat(a.getInventory().contains(Material.ORANGE_CONCRETE, 16)).isTrue();
        assertThat(b.getInventory().contains(Material.STONE, 12)).isTrue();
        var spectator = driver.join("Observer");
        driver.tick(4);
        assertThat(spectator.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        assertThat(stat(spectator, "items_received")).isZero();
    }

    @Test void lowGravityResetsForTheEliminatedPlayerAndWinner() {
        start("low-gravity", false, 2);
        assertThat(a.getAttribute(Attribute.GRAVITY).getBaseValue()).isEqualTo(0.035);
        fall(b);
        driver.tick(1);
        assertThat(a.getAttribute(Attribute.GRAVITY).getBaseValue()).isEqualTo(0.08);
        assertThat(b.getAttribute(Attribute.GRAVITY).getBaseValue()).isEqualTo(0.08);
    }

    @Test void hostedMaceRoundWaitsForStartAndAfkForfeits() {
        start("mace-madness", true, 2);
        driver.tick(20);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        a.setOp(true);
        assertThat(match.hostRequest(a, true)).isOne();
        driver.awaitPhase("pillars", 30);
        assertThat(a.getInventory().contains(Material.MACE)).isTrue();
        assertThat(b.getInventory().contains(Material.WIND_CHARGE, 4)).isTrue();
        driver.tick(30);
        match.activity(a);
        driver.tick(10);
        assertThat(core.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
    }

    @Test void partyArrivalHoldsHostedCountdownUntilTheMissingSeatArrives() {
        start("classic", true, 4);
        var incoming = new org.mockbukkit.mockbukkit.entity.PlayerMock(paper.server(), "LatePartyMember");
        match.assignment(new us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival(
            a.getUniqueId(), "ticket", "solo", List.of(a.getUniqueId(), incoming.getUniqueId()), 1));
        a.setOp(true);
        match.hostRequest(a, true);
        driver.tick(25);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        paper.server().addPlayer(incoming);
        driver.awaitPhase("pillars", 10);
        assertThat(stat(incoming, "games_played")).isOne();
        incoming.disconnect();
        assertThat(stat(incoming, "deaths")).isOne();
    }

    private long stat(Player player, String key) {
        return driver.session().participant(player.getUniqueId()).orElseThrow().stat(key);
    }

    private void fall(Player player) { player.teleport(player.getLocation().subtract(0, 32, 0)); }

    private Player addPlayer(String name) {
        // MockBukkit has no default player gravity attribute in this version.
        var player = new org.mockbukkit.mockbukkit.entity.PlayerMock(paper.server(), name) {
            {
                attributes.put(Attribute.GRAVITY,
                    new org.mockbukkit.mockbukkit.attribute.AttributeInstanceMock(Attribute.GRAVITY, 0.08));
            }
        };
        paper.server().addPlayer(player);
        return player;
    }

    private void start(String modifier, boolean custom, int count) {
        paper.server().addSimpleWorld("lobby");
        var world = paper.server().addSimpleWorld("ring");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var settings = new HashMap<>(Map.of("game.countdown-seconds", "0", "pillars.modifier", modifier,
                "pillars.interval-ticks", "4", "pillars.afk-seconds", "2"));
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("pillars",
                custom ? ServerKind.SERVER_KIND_CUSTOM_GAME : ServerKind.SERVER_KIND_MINIGAME,
                count, Optional.empty(), settings), false);
            var random = new Random(17);
            var rules = PillarsRules.load(new GameSettings(settings, config), config, random);
            var definition = new GameDefinition("pillars", "Pillars", rules.minimum(), rules.seats(), List.of("solo"));
            var session = GameBootstrap.start(plugin, definition, game -> {
                alerts = new DropAlerts(plugin);
                match = new PillarsMatch(game, core, rules, new Ring(rules), world, random, alerts);
                return match.waiting();
            });
            driver = new MatchDriver(paper.server(), session);
        });
        a = addPlayer("Aster");
        b = addPlayer("Birch");
        if (count == 3) driver.join("Third");
        for (Player player : paper.server().getOnlinePlayers()) {
            // MockBukkit does not resolve client-side item display names.
            alerts.set(player, false);
        }
        if (!custom) driver.awaitPhase("pillars", 30);
    }
}
