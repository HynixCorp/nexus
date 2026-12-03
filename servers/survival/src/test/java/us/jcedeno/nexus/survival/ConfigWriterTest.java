package us.jcedeno.nexus.survival;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigWriterTest {
    @TempDir Path data;

    @Test void snapshotCheckpointWaitsForPriorWritesAndReportsDiskFailures() throws Exception {
        var file = data.resolve("config.yml");
        var writer = new ConfigWriter(file, Logger.getAnonymousLogger());
        try {
            writer.save("old");
            writer.save("snapshot").join();
            assertThat(Files.readString(file)).isEqualTo("snapshot");
            Files.delete(file);
            Files.createDirectory(file);
            assertThatThrownBy(() -> writer.save("failed").join()).hasCauseInstanceOf(UncheckedIOException.class);
        } finally {
            writer.close();
        }
    }
}
