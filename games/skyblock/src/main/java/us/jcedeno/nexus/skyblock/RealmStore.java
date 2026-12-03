package us.jcedeno.nexus.skyblock;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class RealmStore implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private final Path path;
    private final ExecutorService io = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("skyblock-store").factory());

    RealmStore(Path path) {
        this.path = path;
    }

    CompletableFuture<RealmState> load() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (Files.notExists(path)) return null;
                try (var reader = Files.newBufferedReader(path)) {
                    return decode(JsonParser.parseReader(reader).getAsJsonObject());
                }
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, io);
    }

    static RealmState decode(JsonObject json) {
        int version = json.get("version").getAsInt();
        switch (version) {
            case 1 -> {
                // Version 1 used the same island and wallet records, before the market outbox existed.
                json.addProperty("version", 2);
            }
            case RealmState.VERSION -> {
                requireFields(json, "grid", "world", "nextSlot", "nextListing", "nextCheckpoint", "islands", "wallets",
                    "listings", "mail", "checkpoints", "invites", "starterClaims", "audit");
                for (var value : json.getAsJsonObject("islands").asMap().values()) {
                    requireFields(value.getAsJsonObject(), "id", "slot", "owner", "season", "nextReset", "visitors",
                        "pvp", "mobs", "time", "weather", "size", "members", "generator", "placed", "completed",
                        "reportedLevel", "trialWindow", "trialKills", "trialPaid", "roster", "warps", "chunks",
                        "devices", "claims");
                }
            }
            default -> throw new IllegalStateException("Unsupported SkyBlock data version " + version);
        }
        var state = GSON.fromJson(json, RealmState.class);
        Objects.requireNonNull(state.grid, "Stored SkyBlock grid");
        Objects.requireNonNull(state.world, "Stored SkyBlock world");
        if (state.nextSlot < 1 || state.nextSlot > state.grid.capacity()
            || state.nextListing < 1 || state.nextCheckpoint < 1) {
            throw new IllegalStateException("Invalid SkyBlock allocation state");
        }
        var slots = new HashSet<Integer>();
        var players = new HashSet<java.util.UUID>();
        state.islands.forEach((id, island) -> {
            if (!id.equals(island.id) || island.slot < 1 || island.slot >= state.nextSlot
                || !slots.add(island.slot) || island.owner == null || !players.add(island.owner)
                || island.size < 0 || island.members < 0 || island.generator < 0) {
                throw new IllegalStateException("Invalid or overlapping SkyBlock island " + id);
            }
            island.roster.forEach((player, role) -> {
                if (!players.add(player) || (role != Island.Role.MEMBER && role != Island.Role.COOP)) {
                    throw new IllegalStateException("Invalid SkyBlock roster entry " + player);
                }
            });
        });
        return state;
    }

    private static void requireFields(JsonObject object, String... keys) {
        for (String key : keys) {
            if (!object.has(key) || object.get(key).isJsonNull()) {
                throw new IllegalStateException("Missing SkyBlock field " + key);
            }
        }
    }

    CompletableFuture<Void> write(RealmState snapshot) {
        return CompletableFuture.runAsync(() -> {
            try {
                save(snapshot);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, io);
    }

    private void save(RealmState snapshot) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path pending = path.resolveSibling(path.getFileName() + ".tmp");
        try (var channel = FileChannel.open(pending, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                 StandardOpenOption.WRITE);
             var writer = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
            GSON.toJson(snapshot, writer);
            writer.flush();
            channel.force(true);
        }
        Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    @Override
    public void close() {
        io.shutdown();
    }
}
