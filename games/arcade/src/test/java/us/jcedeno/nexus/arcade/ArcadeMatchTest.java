package us.jcedeno.nexus.arcade;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class ArcadeMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    private FakeNexusApi api;
    private MatchDriver driver;
    private ArcadeMatch match;
    private Player first;
    private Player second;

    @Test void blockPartyDropsOnlyUnsafeTilesAndReportsSurvival() {
        start(Map.of("game.mode", "blockparty"));
        var round = await(BlockParty.class);
        var unsafe = stageBlockParty();
        driver.tick(21);
        assertThat(unsafe.getBlock().getRelative(0, -1, 0).getType()).isEqualTo(Material.AIR);
        assertThat(round.outcome).isNull();
        driver.awaitPhase("ending", 50);
        assertThat(api.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
            var winner = result.getStatsOrThrow(first.getUniqueId().toString()).getDeltasMap();
            var loser = result.getStatsOrThrow(second.getUniqueId().toString()).getDeltasMap();
            assertThat(winner).containsEntry("games_played", 1L).containsEntry("wins", 1L)
                .containsEntry("blockparty_rounds_survived", 1L).doesNotContainKey("points");
            assertThat(loser).containsEntry("deaths", 1L);
        });
    }

    @Test void failedRoundClosesAdmissionAndRecyclesWithoutPayingParticipation() {
        start(Map.of("game.mode", "quake"));
        await(Quake.class);
        match.fail(new IllegalStateException("fixture arena failure"));
        driver.tick(3);
        assertThat(driver.session().state()).isEqualTo(us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_ENDING);
        assertThat(api.status().results()).isEmpty();
        assertThat(api.status().shutdowns()).hasSize(1);
        assertThat(match.playing()).isNull();
    }

    @Test void mixedRestoresEliminatedPlayersAndReportsACombinedPodium() {
        start(Map.of("game.mode", "mixed", "arcade.rotation", "blockparty,prophunt",
            "arcade.prophunt.hide-seconds", "1", "arcade.prophunt.hunt-seconds", "2"));
        await(BlockParty.class);
        stageBlockParty();
        var hunt = await(PropHunt.class);
        assertThat(hunt.active).containsExactlyInAnyOrder(first.getUniqueId(), second.getUniqueId());
        assertThat(second.getGameMode()).isEqualTo(GameMode.ADVENTURE);
        Player hider = first.getInventory().getItem(0).getType() == Material.TRIPWIRE_HOOK ? first : second;
        Player seeker = hider.equals(first) ? second : first;
        var from = seeker.getLocation();
        var move = new PlayerMoveEvent(seeker, from, from.clone().add(1, 0, 0));
        move.callEvent();
        assertThat(move.getTo()).isEqualTo(from);
        assertThat(hider.canSee(seeker)).isTrue();
        assertThat(seeker.canSee(hider)).isFalse();
        Display model = match.arena.world().getEntitiesByClass(Display.class).stream()
            .filter(display -> display.getLocation().distanceSquared(hider.getLocation()) <= 0.5).findFirst().orElseThrow();
        var offGrid = match.arena.feet(0, 0).add(0.12, 0, 0.18);
        hider.teleport(offGrid);
        driver.tick(2);
        assertThat(model.getLocation()).isEqualTo(rendered(model, offGrid));
        interact(hider, 0);
        Location snapped = match.arena.feet(0, 0);
        assertThat(hider.getLocation()).isEqualTo(snapped);
        assertThat(model.getLocation()).isEqualTo(rendered(model, snapped));
        var lockedMove = new PlayerMoveEvent(hider, snapped, snapped.clone().add(1, 0, 0));
        lockedMove.callEvent();
        assertThat(lockedMove.getTo()).isEqualTo(snapped);
        driver.awaitPhase("ending", 80);
        var result = api.status().results().getFirst();
        assertThat(result.getMode()).isEqualTo("mixed");
        assertThat(result.getParticipantsCount()).isEqualTo(2);
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).contains("Aster");
        assertThat(result.getStatsOrThrow(hider.getUniqueId().toString()).getDeltasMap())
            .containsEntry("prophunt_hider_wins", 1L);
        assertThat(result.getStatsMap().values()).allSatisfy(stats -> assertThat(stats.getDeltasMap())
            .containsEntry("games_played", 1L).containsKey("points"));
        assertThat(seeker.canSee(hider)).isTrue();
    }

    @Test void zombiesRespawnAndConvertTheLastSurvivor() {
        start(Map.of("game.mode", "zombies", "arcade.zombies.release-seconds", "0",
            "arcade.zombies.hit-immunity-ticks", "0", "arcade.zombies.respawn-immunity-ticks", "0",
            "arcade.zombies.infected-health", "1", "arcade.zombies.survivor-health", "1"));
        var zombies = await(Zombies.class);
        Player infected = first.getInventory().getHelmet() != null ? first : second;
        Player survivor = infected.equals(first) ? second : first;
        zombies.hit(survivor, infected);
        assertThat(infected.getGameMode()).isEqualTo(GameMode.ADVENTURE);
        zombies.hit(infected, survivor);
        driver.awaitPhase("ending", 5);
        var result = api.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly(infected.getName());
        assertThat(result.getStatsOrThrow(infected.getUniqueId().toString()).getDeltasMap())
            .containsEntry("zombies_infections", 1L).containsEntry("zombies_infected_wins", 1L);
        assertThat(result.getStatsOrThrow(survivor.getUniqueId().toString()).getDeltasMap())
            .containsEntry("zombies_infected_kills", 1L).containsEntry("deaths", 1L);
    }

    @Test void holeInTheWallEndsWhenOnlyOneRunnerRemains() {
        start(Map.of("game.mode", "holeinthewall"));
        await(HoleInTheWall.class);
        second.teleport(second.getLocation().subtract(0, 5, 0));
        driver.awaitPhase("ending", 5);
        assertThat(api.status().results().getFirst().getWinnersList()).extracting(PlayerRef::getName)
            .containsExactly("Aster");
    }

    @Test void quakeDrawsWithoutAnyFragsAtTheTimeLimit() {
        start(Map.of("game.mode", "quake", "arcade.quake.duration-seconds", "2"));
        await(Quake.class);
        driver.awaitPhase("ending", 45);
        assertThat(api.status().results().getFirst().getWinnersList()).isEmpty();
    }

    @Test void paintballDrawsWhenBothTeamsAreTiedAtTheTimeLimit() {
        start(Map.of("game.mode", "paintball", "arcade.paintball.duration-seconds", "2"));
        await(Paintball.class);
        driver.awaitPhase("ending", 45);
        assertThat(api.status().results().getFirst().getWinnersList()).isEmpty();
    }

    @Test void dragonEscapeReportsTheFirstPlayerToReachTheFinish() {
        start(Map.of("game.mode", "dragonescape"));
        await(DragonEscape.class);
        first.teleport(match.arena.feet(0, 22));
        driver.awaitPhase("ending", 5);
        var result = api.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Aster");
        assertThat(result.getStatsOrThrow(first.getUniqueId().toString()).getDeltasMap())
            .containsEntry("dragonescape_finishes", 1L);
    }

    @Test void customMatchWaitsForItsOwnerAndAllowsAChosenRotation() {
        String owner = UUID.randomUUID().toString();
        start(Map.of("game.mode", "mixed", "arcade.rotation", "blockparty"), Optional.of(owner));
        first.setOp(true);
        assertThat(match.host(first)).isTrue();
        assertThat(match.host(second)).isFalse();
        driver.tick(15);
        assertThat(driver.session().currentPhase().id()).isEqualTo("arcade-waiting");
        assertThat(match.hostRotation(first, "quake,paintball")).isEqualTo(1);
        assertThat(match.hostStart(first)).isEqualTo(1);
        await(Quake.class);
    }

    private void start(Map<String, String> settings) {
        start(settings, Optional.empty());
    }

    private void start(Map<String, String> settings, Optional<String> owner) {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var yaml = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(yaml);
            var overrides = new java.util.LinkedHashMap<>(Map.of("arcade.seed", "17", "game.countdown-seconds", "0",
                "arcade.blockparty.initial-ticks", "20", "arcade.blockparty.minimum-ticks", "15",
                "arcade.intermission-seconds", "1"));
            overrides.putAll(settings);
            api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("arcade",
                owner.isPresent() ? ServerKind.SERVER_KIND_CUSTOM_GAME : ServerKind.SERVER_KIND_MINIGAME,
                2, owner, overrides), false);
            var config = new ArcadeSettings(yaml, overrides);
            var session = GameBootstrap.start(plugin, new GameDefinition("arcade", "Arcade", 2, 2,
                List.of(config.mode())), game -> {
                    match = new ArcadeMatch(plugin, game, api, config);
                    paper.server().getPluginManager().registerEvents(new ArcadeEvents(match), plugin);
                    return match.waiting();
                });
            driver = new MatchDriver(paper.server(), session);
        });
        first = driver.join("Aster");
        second = driver.join("Birch");
    }

    private <T extends Microgame> T await(Class<T> type) {
        for (int i = 0; i < 200 && !type.isInstance(match.playing()); i++) {
            driver.tick(1);
        }
        assertThat(match.playing()).isInstanceOf(type);
        return type.cast(match.playing());
    }

    private Location stageBlockParty() {
        Material target = first.getInventory().getItem(0).getType();
        Location safe = null;
        Location unsafe = null;
        for (int x = -8; x <= 8 && (safe == null || unsafe == null); x++) {
            for (int z = -8; z <= 8; z++) {
                var at = match.arena.feet(x, z);
                if (at.getBlock().getRelative(0, -1, 0).getType() == target) {
                    safe = at;
                } else {
                    unsafe = at;
                }
            }
        }
        assertThat(safe).isNotNull();
        assertThat(unsafe).isNotNull();
        first.teleport(safe);
        second.teleport(unsafe);
        return unsafe;
    }

    private static Location rendered(Display display, Location feet) {
        return display instanceof BlockDisplay ? feet.clone().add(-0.5, 0, -0.5) : feet.clone().add(0, 0.35, 0);
    }

    private static void interact(Player player, int slot) {
        player.getInventory().setHeldItemSlot(slot);
        var item = player.getInventory().getItem(slot);
        new PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, item, null, null, EquipmentSlot.HAND).callEvent();
    }
}
