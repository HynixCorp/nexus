package us.jcedeno.nexus.uhc.match;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Serializes atomic replacement and retirement, coalescing snapshots while a write is in progress. */
final class CheckpointStore implements AutoCloseable {
    private final Gson gson = new Gson();
    private final Path file;
    private final Logger logger;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("uhc-checkpoint").daemon().factory());
    private MatchCheckpoint pending;
    private boolean writing;
    private volatile boolean retired;
    private volatile boolean retiring;
    private volatile long lastWriteNanos;

    CheckpointStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    /**
     * Counts a recovery that is about to begin. The count survives a crash and clears with the next written
     * checkpoint, so it measures consecutive boots that died before the resumed match made progress.
     */
    int recordAttempt() {
        Path counter = attempts();
        int count = 1;
        try {
            if (Files.exists(counter)) count = Integer.parseInt(Files.readString(counter).strip()) + 1;
        } catch (IOException | NumberFormatException unreadable) {
            logger.log(Level.WARNING, "Could not read the UHC recovery counter", unreadable);
        }
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(counter, Integer.toString(count));
        } catch (IOException failure) {
            logger.log(Level.WARNING, "Could not write the UHC recovery counter", failure);
        }
        return count;
    }

    /** Moves an unusable checkpoint aside for inspection so the next boot opens a lobby. */
    synchronized Path quarantine() {
        pending = null;
        try {
            Files.deleteIfExists(attempts());
            if (!Files.exists(file)) return null;
            String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .format(java.time.LocalDateTime.now());
            Path target = file.resolveSibling("match-checkpoint.failed-" + stamp + ".json");
            return Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            logger.log(Level.SEVERE, "Could not quarantine the UHC checkpoint " + file, failure);
            return null;
        }
    }

    private Path attempts() { return file.resolveSibling("match-checkpoint.attempts"); }

    MatchCheckpoint load() throws IOException {
        if (!Files.exists(file)) return null;
        try (var reader = Files.newBufferedReader(file)) {
            MatchCheckpoint checkpoint = gson.fromJson(reader, MatchCheckpoint.class);
            if (checkpoint == null) throw new IOException("Empty UHC checkpoint");
            return checkpoint;
        }
    }

    synchronized void save(MatchCheckpoint checkpoint) {
        if (retired || retiring) return;
        pending = checkpoint;
        if (writing) return;
        writing = true;
        writer.execute(this::drain);
    }

    private void drain() {
        while (true) {
            MatchCheckpoint next;
            synchronized (this) {
                next = pending;
                pending = null;
                if (next == null) {
                    writing = false;
                    return;
                }
            }
            long started = System.nanoTime();
            try {
                write(next);
                lastWriteNanos = System.nanoTime() - started;
            } catch (IOException | RuntimeException failure) {
                logger.log(Level.WARNING, "Could not write UHC checkpoint", failure);
            }
        }
    }

    private void write(MatchCheckpoint checkpoint) throws IOException {
        Path directory = file.getParent();
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "match-", ".tmp");
        try {
            ByteBuffer data = StandardCharsets.UTF_8.encode(gson.toJson(checkpoint));
            try (var output = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                while (data.hasRemaining()) output.write(data);
                output.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(attempts());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    synchronized void retire() {
        if (retired || retiring) return;
        retiring = true;
        pending = null;
        writer.execute(() -> {
            try {
                Files.deleteIfExists(file);
                Files.deleteIfExists(attempts());
                retired = true;
            } catch (IOException failure) {
                logger.log(Level.WARNING, "Could not retire UHC checkpoint", failure);
            } finally {
                retiring = false;
            }
        });
    }

    boolean retired() { return retired; }
    long lastWriteNanos() { return lastWriteNanos; }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                logger.warning("UHC checkpoint writer exceeded the shutdown budget");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
