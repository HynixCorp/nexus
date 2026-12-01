package us.jcedeno.nexus.uhc.world;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldJournalTest {
    private static final String MATCH = "match_0123456789abcdef0123456789abcdef";
    private static final String OTHER = "match_fedcba9876543210fedcba9876543210";
    @TempDir Path temporary;

    @Test void entriesSurviveARestartAndOnlyUnownedWorldsAreOrphans() {
        Path level = temporary.resolve("world");
        var journal = journal();
        journal.record("dimensions/nexusuhc/" + MATCH);
        journal.record("dimensions/nexusuhc/" + MATCH + "_nether");
        journal.record("dimensions\\nexusuhc\\" + OTHER);
        journal.record("dimensions/nexusuhc/" + MATCH);

        var reopened = journal();
        assertThat(reopened.entries()).hasSize(3);
        assertThat(reopened.orphans(level, List.of("dimensions/nexusuhc/" + MATCH, "dimensions/nexusuhc/" + MATCH + "_nether")))
                .containsExactly(level.toAbsolutePath().resolve("dimensions/nexusuhc/" + OTHER));

        reopened.forget("dimensions/nexusuhc/" + OTHER);
        assertThat(journal().orphans(level, List.of())).hasSize(2);
    }

    @Test void neverOffersPathsOutsideTheLevelOrDirectoriesThatAreNotMatchWorlds() throws Exception {
        Path level = temporary.resolve("world");
        Files.writeString(temporary.resolve("match-worlds.txt"), String.join("\n",
                "../" + MATCH, "", ".", "dimensions/minecraft/overworld", "dimensions/nexusuhc/match_short",
                temporary.resolve(OTHER).toString(), "dimensions/nexusuhc/" + MATCH + "/region",
                "dimensions/nexusuhc/" + MATCH + "_end"));

        assertThat(journal().orphans(level, List.of()))
                .containsExactly(level.toAbsolutePath().resolve("dimensions/nexusuhc/" + MATCH + "_end"));
    }

    @Test void releaseForgetsEverythingWithoutOfferingItForDeletion() {
        var journal = journal();
        journal.record("dimensions/nexusuhc/" + MATCH);

        assertThat(journal.release()).containsExactly("dimensions/nexusuhc/" + MATCH);
        assertThat(journal.release()).isEmpty();
        assertThat(journal().orphans(temporary, List.of())).isEmpty();
    }

    private WorldJournal journal() {
        return new WorldJournal(temporary.resolve("match-worlds.txt"), Logger.getLogger("WorldJournalTest"));
    }
}
