package us.jcedeno.nexus.buildbattle;

import static org.assertj.core.api.Assertions.assertThat;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.buildbattle.PlotBounds.Cell;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class BuildBattleMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    private BuildMatch buildBattle;
    private FakeNexusApi api;
    private MatchDriver driver;
    private Player builder;
    private Player other;
    private Plot plot;

    @Test void separatesPlotsProtectsFloorsAndCapsMovementAndBuildHeight() {
        start();
        assertThat(builder.getGameMode()).isEqualTo(GameMode.CREATIVE);
        assertThat(place(plot.spawn(builder.getWorld(), false).add(1, 0, 0).getBlock(), Material.COPPER_GRATE)).isFalse();
        assertThat(place(other.getLocation().getBlock(), Material.COPPER_GRATE)).isTrue();
        assertThat(place(builder.getLocation().subtract(0, 1, 0).getBlock(), Material.COPPER_GRATE)).isTrue();
        assertThat(place(builder.getLocation().add(0, plot.bounds.height(), 0).getBlock(), Material.COPPER_GRATE)).isTrue();
        var leave = new PlayerMoveEvent(builder, builder.getLocation(), other.getLocation());
        var high = new PlayerMoveEvent(builder, builder.getLocation(), builder.getLocation().add(0, plot.bounds.height() + 3, 0));
        leave.callEvent();
        high.callEvent();
        assertThat(leave.isCancelled()).isTrue();
        assertThat(high.isCancelled()).isTrue();
        assertThat(plot.changed).hasSize(1);
    }

    @Test void rejectsTheEntireMultiBlockPlacementWhenOnlyOneHalfFits() {
        start();
        var bottom = builder.getWorld().getBlockAt(plot.bounds.minX(), plot.bounds.topY(), plot.bounds.minZ());
        var top = bottom.getRelative(BlockFace.UP);
        var states = List.of(bottom.getState(), top.getState());
        bottom.setType(Material.PALE_OAK_DOOR, false);
        top.setType(Material.PALE_OAK_DOOR, false);
        var event = new BlockMultiPlaceEvent(states, bottom.getRelative(BlockFace.DOWN),
            ItemStack.of(Material.PALE_OAK_DOOR), builder, true, EquipmentSlot.HAND);
        event.callEvent();
        assertThat(event.isCancelled()).isTrue();
        assertThat(plot.changed).isEmpty();
    }

    @Test void enforcesRedstoneFluidAndTntRulesAndStopsAutonomousChanges() {
        start();
        var first = builder.getLocation().add(1, 0, 0).getBlock();
        var second = first.getRelative(BlockFace.EAST);
        var third = second.getRelative(BlockFace.EAST);
        assertThat(place(first, Material.OBSERVER)).isFalse();
        assertThat(place(second, Material.REDSTONE_BLOCK)).isTrue();
        assertThat(place(third, Material.TNT)).isTrue();

        var water = bucket(second, Material.WATER_BUCKET);
        var lava = bucket(third, Material.LAVA_BUCKET);
        water.callEvent();
        lava.callEvent();
        assertThat(water.isCancelled()).isFalse();
        assertThat(lava.isCancelled()).isTrue();
        assertThat(plot.fluids).containsExactly(Cell.of(second));

        var flow = new BlockFromToEvent(second, third);
        var ignite = new BlockIgniteEvent(third, BlockIgniteEvent.IgniteCause.LAVA, second);
        var piston = new BlockPistonExtendEvent(first, List.of(second), BlockFace.EAST);
        flow.callEvent();
        ignite.callEvent();
        piston.callEvent();
        assertThat(flow.isCancelled()).isTrue();
        assertThat(ignite.isCancelled()).isTrue();
        assertThat(piston.isCancelled()).isTrue();
    }

    @Test void reviewsAreReadOnlyAndAnotherPlotCannotBeTargetedByExternalTeleports() {
        start();
        assertThat(place(builder.getLocation().add(1, 0, 0).getBlock(), Material.PALE_OAK_PLANKS)).isFalse();
        var destination = other.getLocation();
        assertThat(builder.teleport(destination)).isFalse();
        driver.awaitPhase("review", 120);
        assertThat(builder.getGameMode()).isEqualTo(GameMode.ADVENTURE);
        assertThat(other.getGameMode()).isEqualTo(GameMode.ADVENTURE);
        assertThat(buildBattle.editable(builder)).isNull();
        assertThat(buildBattle.rate(builder, 6)).isZero();
        assertThat(buildBattle.rate(other, 4)).isEqualTo(1);
        assertThat(buildBattle.rate(other, 6)).isZero();
    }

    @Test void resetsOnlyTheSelectedPlotAndRestoresItsFloor() {
        start();
        var tile = builder.getLocation().getBlock();
        var otherTile = other.getLocation().getBlock();
        otherTile.setType(Material.TUFF_BRICKS, false);
        assertThat(place(tile, Material.COPPER_GRATE)).isFalse();
        buildBattle.board().floor(plot, Material.BAMBOO_PLANKS);
        driver.tick(3);
        assertThat(tile.getRelative(BlockFace.DOWN).getType()).isEqualTo(Material.BAMBOO_PLANKS);
        buildBattle.board().reset(plot);
        assertThat(buildBattle.editable(builder)).isNull();
        driver.tick(3);
        assertThat(tile.getType()).isEqualTo(Material.AIR);
        assertThat(tile.getRelative(BlockFace.DOWN).getType()).isEqualTo(Plot.FLOOR);
        assertThat(otherTile.getType()).isEqualTo(Material.TUFF_BRICKS);
        assertThat(plot.submitted()).isFalse();
    }

    @Test void doublesShareTwoPlotsAndBothTeammatesCanBuild() {
        start(ServerKind.SERVER_KIND_MINIGAME, Map.of("game.mode", "teams", "game.max-players", "4"));
        var third = driver.join("Cedar");
        var fourth = driver.join("Dune");
        driver.awaitPhase("build", 170);
        var assignments = List.of(builder, other, third, fourth).stream().map(buildBattle::editable).toList();
        assertThat(assignments).doesNotContainNull();
        assertThat(assignments.stream().distinct().toList()).hasSize(2).allSatisfy(team -> {
            assertThat(team.owners).hasSize(2);
            assertThat(assignments.stream().filter(candidate -> candidate == team)).hasSize(2);
        });
    }

    @Test void hostedGuessRoundAcceptsAnAnswerPrivatelyAndReportsTheWinner() {
        start(ServerKind.SERVER_KIND_CUSTOM_GAME, Map.of("game.mode", "guess-the-build", "buildbattle.guess.max-rounds", "1",
            "buildbattle.podium-seconds", "2"));
        driver.tick(80);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");
        builder.setOp(true);
        assertThat(buildBattle.hostThemes(builder, "Water Mill | Arctic Fox | Paper Lantern")).isEqualTo(1);
        assertThat(buildBattle.hostStart(builder)).isEqualTo(1);
        driver.awaitPhase("guess", 60);
        Player actualBuilder = builder.getGameMode() == GameMode.CREATIVE ? builder : other;
        Player guesser = actualBuilder == builder ? other : builder;
        for (String possible : List.of("Water Mill", "Arctic Fox", "Paper Lantern")) {
            assertThat(guess(actualBuilder, possible)).isTrue();
            assertThat(guess(guesser, possible)).isTrue();
        }
        driver.awaitPhase("ending", 60);
        assertThat(api.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly(guesser.getName());
            assertThat(result.getStatsOrThrow(guesser.getUniqueId().toString()).getDeltasMap())
                .containsEntry("games_played", 1L).containsEntry("guesses_correct", 1L)
                .containsEntry("wins", 1L).containsEntry("top3_finishes", 1L);
        });
    }

    private static boolean guess(Player player, String input) {
        Component message = Component.text(input);
        var event = new AsyncChatEvent(false, player, Set.of(), ChatRenderer.defaultRenderer(), message, message,
            SignedMessage.system(input, null));
        event.callEvent();
        return event.isCancelled();
    }

    private PlayerBucketEmptyEvent bucket(Block block, Material fluid) {
        return new PlayerBucketEmptyEvent(builder, block, block.getRelative(BlockFace.DOWN), BlockFace.UP,
            fluid, ItemStack.of(Material.BUCKET), EquipmentSlot.HAND);
    }

    private boolean place(Block block, Material material) {
        var previous = block.getState();
        block.setType(material, false);
        var event = new BlockPlaceEvent(block, previous, block.getRelative(BlockFace.DOWN), ItemStack.of(material),
            builder, true, EquipmentSlot.HAND);
        event.callEvent();
        if (event.isCancelled()) previous.update(true, false);
        return event.isCancelled();
    }

    private void start() {
        start(ServerKind.SERVER_KIND_MINIGAME, Map.of());
        driver.awaitPhase("build", 150);
        plot = buildBattle.editable(builder);
        assertThat(plot).isNotNull();
    }

    private void start(ServerKind kind, Map<String, String> extraSettings) {
        paper.server().addSimpleWorld("build-lobby");
        paper.enable(plugin -> {
            var defaults = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(defaults);
            var overrides = new HashMap<>(Map.of("game.countdown-seconds", "1", "buildbattle.ballot-seconds", "3",
                "buildbattle.build-seconds", "5", "buildbattle.review-seconds", "3",
                "buildbattle.plot.max-redstone", "1", "buildbattle.plot.max-fluids", "1"));
            overrides.putAll(extraSettings);
            int capacity = Integer.parseInt(overrides.getOrDefault("game.max-players", "2"));
            api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("buildbattle", kind, capacity, Optional.empty(), overrides), false);
            var settings = BuildSettings.load(new GameSettings(overrides, defaults), capacity);
            var themes = ThemeDeck.load(MatchDriver.yaml(getClass(), "themes.yml"));
            var definition = new GameDefinition("buildbattle", "Build Battle", settings.minimum(),
                settings.capacity(), List.of("solo", "teams", "pro", "guess-the-build"));
            var session = GameBootstrap.start(plugin, definition, Map.of("teams", "doubles"), game -> {
                    buildBattle = new BuildMatch(plugin, game, api, settings, themes);
                    var manager = paper.server().getPluginManager();
                    manager.registerEvents(new PlotProtection(buildBattle::editable, player -> buildBattle.guessMode(), settings.plot()), plugin);
                    manager.registerEvents(new ArenaRules(buildBattle), plugin);
                    return buildBattle.waiting();
                });
            driver = new MatchDriver(paper.server(), session);
        });
        builder = driver.join("Aster");
        other = driver.join("Birch");
    }
}
