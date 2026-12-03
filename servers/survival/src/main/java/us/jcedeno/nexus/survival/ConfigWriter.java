package us.jcedeno.nexus.survival;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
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

    CompletableFuture<Void> save(String yaml) {
        return CompletableFuture.runAsync(() -> {
            Path temp = null;
            try {
                temp = Files.createTempFile(path.getParent(), "settings-", ".tmp");
                Files.writeString(temp, yaml);
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                logger.log(Level.SEVERE, "Could not persist survival settings", error);
                throw new UncheckedIOException(error);
            } finally {
                if (temp != null) {
                    try { Files.deleteIfExists(temp); }
                    catch (IOException error) { logger.log(Level.WARNING, "Could not remove temporary settings", error); }
                }
            }
        }, worker);
    }

    /**
     * Stops accepting writes and waits briefly for queued snapshots, so a settings change made just before
     * shutdown is persisted before the agent snapshots {@code /data}.
     */
    void close() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                logger.warning("Survival settings writer did not finish within 5s; the latest change may be lost");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.warning("Interrupted while flushing survival settings");
        }
    }
}
