package us.jcedeno.nexus.survival;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Writes immutable YAML snapshots in submission order without blocking the tick thread. */
final class ConfigWriter {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("survival-config").factory());
    private final Path path;
    private final Logger logger;

    ConfigWriter(Path path, Logger logger) {
        this.path = path;
        this.logger = logger;
    }

    void save(String yaml) {
        worker.execute(() -> {
            Path temp = null;
            try {
                temp = Files.createTempFile(path.getParent(), "settings-", ".tmp");
                Files.writeString(temp, yaml);
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                logger.log(Level.SEVERE, "Could not persist survival settings", error);
            } finally {
                if (temp != null) {
                    try { Files.deleteIfExists(temp); }
                    catch (IOException error) { logger.log(Level.WARNING, "Could not remove temporary settings", error); }
                }
            }
        });
    }

    void close() { worker.shutdown(); }
}
