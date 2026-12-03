package us.jcedeno.nexus.races;

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import us.jcedeno.nexus.client.preferences.PreferencesClient;
import us.jcedeno.nexus.proto.v1.PreferenceScope;

final class RaceRecords implements AutoCloseable {
    record Value(long millis, long version) {}

    interface Storage extends AutoCloseable {
        CompletableFuture<Value> read(UUID player);
        CompletableFuture<?> write(UUID player, long window, long version);
        @Override void close();
    }

    private final Storage storage;

    private final long minimumMillis;

    RaceRecords(Storage storage, long minimumMillis) {
        this.storage = storage;
        this.minimumMillis = minimumMillis;
    }

    boolean plausible(long millis) { return millis >= minimumMillis; }

    static RaceRecords open(PreferencesClient client, Path directory, RaceSettings settings) {
        String namespace = "races.best." + settings.mode().id() + "." + settings.course();
        return new RaceRecords(client == null ? new Local(directory.resolve(namespace + ".properties")) : new Remote(client, namespace), settings.minimumBestMillis());
    }

    CompletableFuture<Long> best(UUID player) {
        return storage.read(player).thenApply(value -> plausible(value.millis()) ? value.millis() : 0L);
    }

    CompletableFuture<Boolean> record(UUID player, long millis) {
        if (millis <= 0) throw new IllegalArgumentException("Elapsed time must be positive");
        if (!plausible(millis)) return CompletableFuture.completedFuture(false);
        return improve(player, millis, 3);
    }

    private CompletableFuture<Boolean> improve(UUID player, long millis, int attempts) {
        return storage.read(player).thenCompose(previous -> {
            if (plausible(previous.millis()) && previous.millis() <= millis) return CompletableFuture.completedFuture(false);
            return storage.write(player, millis, previous.version()).thenApply(ignored -> true)
                .exceptionallyCompose(error -> attempts > 1
                    ? improve(player, millis, attempts - 1) : CompletableFuture.failedFuture(error));
        });
    }

    @Override public void close() { storage.close(); }

    private record Remote(PreferencesClient client, String namespace) implements Storage {
        private PreferenceScope scope(UUID player) { return PreferencesClient.player(player, namespace); }

        @Override public CompletableFuture<Value> read(UUID player) {
            return client.list(scope(player)).thenApply(response -> response.getDocumentsList().stream()
                .filter(doc -> doc.getSlot() == 0).findFirst()
                .map(doc -> new Value(parse(doc.getData().toStringUtf8()), doc.getVersion()))
                .orElse(new Value(0, 0)));
        }

        @Override public CompletableFuture<?> write(UUID player, long millis, long version) {
            return client.put(scope(player), 0, ByteString.copyFromUtf8(Long.toString(millis)), version);
        }

        @Override public void close() { client.close(); }
    }

    private static final class Local implements Storage {
        private final Path file;
        private final ExecutorService io = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("races-best").factory());

        Local(Path file) { this.file = file; }

        @Override public CompletableFuture<Value> read(UUID player) {
            return CompletableFuture.supplyAsync(() -> {
                long millis = parse(load().getProperty(player.toString()));
                return new Value(millis, millis);
            }, io);
        }

        @Override public CompletableFuture<?> write(UUID player, long millis, long version) {
            return CompletableFuture.runAsync(() -> {
                var values = load();
                String key = player.toString();
                long previous = parse(values.getProperty(key));
                if (previous != version) throw new IllegalStateException("Personal best changed before the write");
                values.setProperty(key, Long.toString(millis));
                try {
                    Files.createDirectories(file.getParent());
                    Path temp = Files.createTempFile(file.getParent(), "race-record-", ".tmp");
                    try {
                        try (var stream = Files.newOutputStream(temp)) {
                            values.store(stream, "Nexus Races personal bests");
                        }
                        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }, io);
        }

        private Properties load() {
            var values = new Properties();
            try {
                if (Files.exists(file)) {
                    try (var stream = Files.newInputStream(file)) {
                        values.load(stream);
                    }
                }
                return values;
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }

        @Override public void close() { io.shutdown(); }
    }

    private static long parse(String data) {
        if (data == null) return 0;
        try {
            return Math.max(0, Long.parseLong(data));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
