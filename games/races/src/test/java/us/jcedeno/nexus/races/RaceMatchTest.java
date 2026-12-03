package us.jcedeno.nexus.races;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerMoveEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import us.jcedeno.nexus.races.RaceRecords.Storage;
import us.jcedeno.nexus.races.RaceRecords.Value;

class RaceMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test
    void dropperRejectsTheWrongShaftAndReportsTheFirstFinisher() {
        var lobby = paper.server().addSimpleWorld("lobby");
        var world = paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            var settings = Map.of("game.countdown-seconds", "0", "races.dropper.shafts", "2");
            var api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("races",
                ServerKind.SERVER_KIND_MINIGAME, 2, Optional.empty(), settings), true);
            var rules = RaceSettings.load(MatchDriver.yaml(getClass(), "config.yml"), api.context());
            var course = new RaceCourse(rules);
            var arena = mock(RaceArena.class);
            when(arena.prepare()).thenReturn(true);
            var storage = mock(Storage.class);
            when(storage.read(any())).thenReturn(CompletableFuture.completedFuture(new Value(999999, 1)));
            when(storage.write(any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(ignored -> CompletableFuture.completedFuture(null));
            var session = GameBootstrap.start(plugin, new GameDefinition("races", "Races", 2, 2,
                RaceSettings.Mode.ids()), game -> {
                var match = new RaceMatch(game, api, rules, course, arena, new RaceRecords(storage, 900_000), world, lobby.getSpawnLocation());
                paper.server().getPluginManager().registerEvents(new RaceEvents(match), plugin);
                return match.waiting();
            });
            var driver = new MatchDriver(paper.server(), session);
            var first = driver.join("Birch");
            var second = driver.join("Cedar");
            driver.awaitPhase("race", 5);

            move(first, new Location(world, 16.5, 65.5, 0.5));
            assertThat(first.getLocation()).isEqualTo(course.start(world, 0, 0, RaceSettings.Mode.DROPPER));
            move(first, new Location(world, 0.5, 65.5, 0.5));
            assertThat(first.getLocation()).isEqualTo(course.start(world, 0, 1, RaceSettings.Mode.DROPPER));
            move(first, new Location(world, 16.5, 65.5, 0.5));
            assertThat(first.getGameMode()).isEqualTo(GameMode.SPECTATOR);

            move(second, new Location(world, 0.5, 65.5, 0.5));
            move(second, new Location(world, 16.5, 65.5, 0.5));
            driver.tick(1);
            driver.expectState(GameState.GAME_STATE_ENDING);
            assertThat(api.status().results()).singleElement().satisfies(result -> {
                assertThat(result.getWinnersList()).extracting(p -> p.getName()).containsExactly("Birch");
                var counts = result.getStatsOrThrow(first.getUniqueId().toString()).getDeltasMap();
                assertThat(counts).containsAllEntriesOf(Map.of("games_played", 1L, "wins", 1L, "resets", 1L, "deaths", 1L, "finishes", 1L));
                assertThat(counts).doesNotContainKey("best_time_ms");
                assertThat(result.getParticipantsList()).extracting(p -> p.getName()).containsExactlyElementsOf(List.of("Birch", "Cedar"));
            });
        });
    }

    private static void move(Player player, Location to) {
        new PlayerMoveEvent(player, player.getLocation(), to).callEvent();
    }
}
