package us.jcedeno.nexus.game.world;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.*;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.Plugin;

/** Owns disposable worlds it creates. Only unoccupied owned worlds can be retired. */
public final class WorldReset {
    private final Plugin plugin;
    private final Set<UUID> owned = new HashSet<>();
    public WorldReset(Plugin plugin) { this.plugin = plugin; }

    /** Creates a new uniquely named disposable world. Call on the server thread. */
    public World create(String prefix, ChunkGenerator generator) {
        requireMainThread();
        if (!prefix.matches("[a-z0-9_]{1,40}")) throw new IllegalArgumentException("invalid world prefix");
        String name = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        World world = Objects.requireNonNull(new WorldCreator(name).generator(generator).generateStructures(false).createWorld());
        owned.add(world.getUID());
        return world;
    }

    /** Unloads without saving, then deletes the retired world's directory off-thread. */
    public CompletableFuture<Void> delete(World world) {
        requireMainThread();
        if (!owned.contains(world.getUID()) || !world.getPlayers().isEmpty()) throw new IllegalStateException("World must be owned and empty");
        Path folder = world.getWorldPath().toAbsolutePath().normalize();
        Path level = Bukkit.getServer().getLevelDirectory().toAbsolutePath().normalize();
        if (level.startsWith(folder) || Bukkit.getWorlds().stream().anyMatch(other -> other != world &&
                other.getWorldPath().toAbsolutePath().normalize().startsWith(folder)))
            throw new IllegalStateException("Directory shared with another world");
        if (!Bukkit.unloadWorld(world, false)) throw new IllegalStateException("World unload refused");
        owned.remove(world.getUID());
        return CompletableFuture.runAsync(() -> {
            try {
                Files.walkFileTree(folder, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                        if (error != null) throw error;
                        Files.delete(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException error) { throw new CompletionException(error); }
        });
    }

    /** Replaces an empty owned world after retirement has finished. Returns the new world on the server thread. */
    public CompletableFuture<World> reset(World old, String prefix, ChunkGenerator generator) {
        return delete(old).thenApplyAsync(ignored -> create(prefix, generator), task -> Bukkit.getScheduler().runTask(plugin, task));
    }

    private static void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("World lifecycle requires main thread");
    }
}
