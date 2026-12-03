package us.jcedeno.nexus.lifesteal;

import com.google.gson.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** A single writer coalesces immutable JSON snapshots and atomically replaces the previous ledger. */
final class SeasonStore implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final Path path;
    private final ExecutorService io = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("lifesteal-ledger").factory());
    private final Consumer<Throwable> onFailure;
    private Checkpoint pending;
    private long revision;
    private long savedRevision;

    private record Checkpoint(long revision, String json) {}
    private boolean writing;
    SeasonStore(Path path, Consumer<Throwable> onFailure) { this.path = path; this.onFailure = onFailure; }

    CompletableFuture<Season> open(String season, long start, long end) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (season == null || season.isBlank()) throw new IOException("Missing season.id");
                Files.createDirectories(path.getParent());
                String json;
                try { json = Files.readString(path); }
                catch (NoSuchFileException absent) {
                    if (end <= start) throw new IOException("season.ends must follow season.starts");
                    var fresh = new Season();
                    fresh.id = season;
                    fresh.starts = start;
                    fresh.ends = end;
                    replace(JSON.toJson(fresh));
                    return fresh;
                }
                JsonObject root = JsonParser.parseString(json).getAsJsonObject();
                int version = root.get("version").getAsInt();
                if (version == 1) { // v1 had no trial chamber receipts
                    root.add("chambers", new JsonArray());
                    root.addProperty("version", 2);
                } else if (version != 2) throw new IOException("Unsupported ledger version " + version);
                if (version == 2) {
                    requireFields(root, "id", "starts", "ends", "closed", "members", "claims", "pairs",
                        "bounties", "chambers", "podium");
                    // inventoryEscrow was introduced during v2. Older saves legitimately omit it.
                    for (var value : root.getAsJsonObject("members").asMap().values()) {
                        requireFields(value.getAsJsonObject(), "name", "hearts", "purse", "joined", "needsSpawn", "stats");
                    }
                }
                var saved = JSON.fromJson(root, Season.class);
                if (!season.equals(saved.id) || saved.ends <= saved.starts)
                    throw new IOException("Season ledger mismatch. Restore the matching realm and configuration.");
                if (saved.members == null || saved.claims == null || saved.pairs == null || saved.bounties == null ||
                    saved.chambers == null || saved.podium == null || saved.inventoryEscrow == null ||
                    saved.inventoryEscrow.entrySet().stream().anyMatch(entry -> !saved.members.containsKey(entry.getKey()) ||
                        entry.getValue() == null || entry.getValue().receipt() == null || entry.getValue().contents() == null) ||
                    saved.members.values().stream().anyMatch(
                    m -> m == null || m.name == null || m.hearts < 0 || m.purse < 0 || m.stats == null))
                    throw new IOException("Invalid season ledger");
                return saved;
            } catch (IOException ex) { throw new UncheckedIOException(ex); }
        }, io);
    }
    private static void requireFields(JsonObject object, String... keys) throws IOException {
        for (String key : keys) {
            if (!object.has(key) || object.get(key).isJsonNull()) throw new IOException("Missing season field " + key);
        }
    }

    synchronized void save(Season state) {
        pending = checkpoint(state);
        if (writing) return;
        writing = true;
        io.execute(this::flush);
    }
    private Checkpoint checkpoint(Season state) {
        return new Checkpoint(++revision, JSON.toJson(state));
    }

    synchronized CompletableFuture<Void> checkpointForSnapshot(Season state) {
        var checkpoint = checkpoint(state);
        return CompletableFuture.runAsync(() -> {
            try { replaceIfNewer(checkpoint); } catch (IOException ex) { throw new UncheckedIOException(ex); }
        }, io);
    }

    private void flush() {
        while (true) {
            Checkpoint next;
            synchronized (this) {
                next = pending;
                pending = null;
                if (next == null) { writing = false; return; }
            }
            try { replaceIfNewer(next); } catch (IOException ex) { onFailure.accept(ex); }
        }
    }
    private void replaceIfNewer(Checkpoint next) throws IOException {
        // The coalescer may consume a newer save ahead of a queued explicit checkpoint.
        if (next.revision() <= savedRevision) return;
        replace(next.json());
        savedRevision = next.revision();
    }

    private void replace(String json) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (var file = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            var bytes = ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
        Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
    @Override public void close() { io.close(); }
}
