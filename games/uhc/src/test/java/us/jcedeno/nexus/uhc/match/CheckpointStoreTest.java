package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.World.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.team.UhcTeams;
import us.jcedeno.nexus.uhc.world.MatchWorlds;

class CheckpointStoreTest {
    @TempDir Path directory;

    @Test
    void keepsNewestCheckpointAfterShutdownAndRoundTripsRosterAndBorder() throws Exception {
        Path file = directory.resolve("match-checkpoint.json");
        MatchCheckpoint older = checkpoint(40);
        MatchCheckpoint latest = checkpoint(60);
        try (var store = store(file)) {
            store.save(older);
            store.save(latest);
        }

        try (var store = store(file)) {
            assertThat(store.load()).isEqualTo(latest);
        }
        try (var entries = Files.list(directory)) {
            assertThat(entries.toList()).containsExactly(file);
        }
    }

    @Test
    void retirementCannotBeOverwrittenByAQueuedCheckpoint() throws Exception {
        Path file = directory.resolve("match-checkpoint.json");
        try (var store = store(file)) {
            store.save(checkpoint(40));
            store.retire();
            store.save(checkpoint(60));
        }
        assertThat(file).doesNotExist();
    }

    @Test
    void malformedCheckpointRemainsOnDiskForInspection() throws Exception {
        Path file = directory.resolve("match-checkpoint.json");
        Files.writeString(file, "{\"version\":2}");
        try (var store = store(file)) {
            assertThatThrownBy(store::load).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
        assertThat(file).exists();
    }

    private static CheckpointStore store(Path file) {
        return new CheckpointStore(file, Logger.getLogger(CheckpointStoreTest.class.getName()));
    }

    private static MatchCheckpoint checkpoint(long ticks) {
        UUID player = UUID.randomUUID();
        UUID attacker = UUID.randomUUID();
        var participant = new UhcSession.SavedEntrant(player, "Entrant", State.DISCONNECTED, Map.of("kills", 2L),
                Map.of(attacker, 40L), 33.5, 20.0, 500_000_000, ticks);
        var position = new MatchWorlds.Position(Environment.NORMAL, 0.5, 66, 0.5, 0, 0);
        return new MatchCheckpoint(MatchCheckpoint.VERSION, UhcStage.MEETUP, ticks, true,
                Map.of(Rule.SCENARIOS, "noclean"), Set.of(player.toString()),
                new MatchWorlds.Saved("match_test", 17,
                        Map.of(Environment.NORMAL, new MatchWorlds.Dimension(UUID.randomUUID(), "dimensions/match_test")),
                        position, true, 123.45),
                new UhcSession.Saved(UUID.randomUUID(), ticks, List.of(participant)),
                new UhcTeams.Saved(1, false, List.of(new UhcTeams.Group("t1", "Team 1", "red", List.of(player)))),
                Map.of(), Map.of(), Map.of("t1", "encoded-inventory"),
                Map.of("noclean", Map.of(player.toString(), "70")));
    }
}
