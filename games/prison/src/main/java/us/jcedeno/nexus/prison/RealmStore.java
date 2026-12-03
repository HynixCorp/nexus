package us.jcedeno.nexus.prison;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.BufferedWriter;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One serial writer; final flush follows any pending checkpoint before Paper exits. */
final class RealmStore {
    private final Path file;
    private final Logger logger;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Gson gson = new Gson();
    private Realm writer = new Realm();
    private volatile long committed = -1;
    private CompletableFuture<?> pending = CompletableFuture.completedFuture(null);

    RealmStore(Path file, Logger logger) { this.file = file; this.logger = logger; }

    CompletableFuture<Realm> load() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (Files.notExists(file)) return new Realm();
                var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                int schema = json.get("version").getAsInt();
                if (schema != 1 && schema != Realm.VERSION) throw new IOException("Unknown Prison schema " + schema);
                if (!json.has("players") || json.get("players").isJsonNull()) throw new IOException("Missing players");
                // v1 contained player balances, ranks and backpacks, before deeds and the exchange.
                if (schema == 1) json.addProperty("version", Realm.VERSION);
                else for (String key : new String[]{"listings", "sales", "nextDeed", "nextListing"})
                    if (!json.has(key) || json.get(key).isJsonNull()) throw new IOException("Missing " + key);
                if (schema == Realm.VERSION) {
                    for (var player : json.getAsJsonObject("players").asMap().values()) {
                        var miner = player.getAsJsonObject();
                        // lastReportedHour was introduced after v2 and has a migration default.
                        for (String key : new String[]{"name", "rank", "prestige", "bag", "deed", "efficiency",
                            "fortune", "wind", "multiplier", "backpack", "autosell", "balance", "blocksMined",
                            "rankups", "sessions"}) {
                            if (!miner.has(key) || miner.get(key).isJsonNull()) throw new IOException("Missing miner field " + key);
                        }
                    }
                }
                var realm = gson.fromJson(json, Realm.class);
                realm.validate();
                writer = realm.writerCopy();
                return realm;
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }, io);
    }

    void checkpoint(Realm realm) {
        if (realm.revision == committed || !pending.isDone()) return;
        pending = checkpointForSnapshot(realm).whenComplete((unused, error) -> {
            if (error != null) logger.log(Level.SEVERE, "Prison checkpoint failed; will retry", error);
        });
    }

    CompletableFuture<Void> checkpointForSnapshot(Realm realm) {
        var changes = realm.drainChanges();
        return CompletableFuture.runAsync(() -> {
            changes.accept(writer);
            if (writer.revision != committed) write(writer);
        }, io);
    }

    void close(Realm realm) {
        try {
            if (realm != null && realm.revision != committed)
                CompletableFuture.runAsync(() -> write(realm), io).join();
        } finally { io.shutdown(); }
    }

    private void write(Realm realm) {
        var temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            try (var ch = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
                 var stream = new BufferedWriter(Channels.newWriter(ch, StandardCharsets.UTF_8))) {
                gson.toJson(realm, stream);
                stream.flush();
                ch.force(true);
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            committed = realm.revision;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
