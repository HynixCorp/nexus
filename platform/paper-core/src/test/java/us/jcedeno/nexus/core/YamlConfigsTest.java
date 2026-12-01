package us.jcedeno.nexus.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.core.config.YamlConfigs;

class YamlConfigsTest {
    record MatchConfig(int maxPlayers, Timing timer) {}
    record Timing(int startSeconds, int endSeconds) {}

    @TempDir
    Path folder;

    @Test
    void writesNestedDefaultsThenPreservesEditedAndMissingValues() throws Exception {
        Path file = folder.resolve("sub/game.yml");
        MatchConfig defaults = new MatchConfig(24, new Timing(30, 10));
        assertThat(YamlConfigs.load(file, MatchConfig.class, defaults)).isEqualTo(defaults);
        assertThat(Files.readString(file)).contains("max-players: 24", "start-seconds: 30");
        Files.writeString(file, "max-players: 12\ntimer:\n  end-seconds: 4\n");

        assertThat(YamlConfigs.load(file, MatchConfig.class, defaults)).isEqualTo(new MatchConfig(12, new Timing(30, 4)));
        assertThat(Files.readString(file)).doesNotContain("start-seconds");
    }
}
