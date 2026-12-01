package us.jcedeno.nexus.uhc.world;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Durable list of the match world directories this plugin created, relative to the server's level directory.
 * A crash before the first checkpoint, or during scatter, leaves worlds that no match owns. The journal lets the
 * next boot find and delete exactly those directories without guessing at Paper's world layout.
 */
public final class WorldJournal {
    private static final Pattern MATCH_WORLD = Pattern.compile("match_[0-9a-f]{32}(_nether|_end)?");
    private final Path file;
    private final Logger logger;
    private final Set<String> entries = new LinkedHashSet<>();

    /** Loads the entries written by earlier runs. An unreadable journal starts empty. */
    public WorldJournal(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
        try {
            if (Files.exists(file)) {
                Files.readAllLines(file).stream().map(String::strip).filter(line -> !line.isEmpty()).forEach(entries::add);
            }
        } catch (IOException failure) {
            logger.log(Level.WARNING, "Could not read the UHC world journal", failure);
        }
    }

    /** Remembers a created world directory before any chunk is written to it. */
    public synchronized void record(String relativePath) {
        if (entries.add(normalize(relativePath))) write();
    }

    /** Forgets a directory that was deleted, or one that is deliberately left on disk. */
    public synchronized void forget(String relativePath) {
        if (entries.remove(normalize(relativePath))) write();
    }

    /** Forgets every directory without deleting it and returns what was listed. */
    public synchronized List<String> release() {
        var released = List.copyOf(entries);
        if (!entries.isEmpty()) {
            entries.clear();
            write();
        }
        return released;
    }

    /** Listed directories that the caller does not own, restricted to safe match world paths inside the level. */
    public synchronized List<Path> orphans(Path level, Collection<String> owned) {
        Path root = level.toAbsolutePath().normalize();
        Set<String> keep = new LinkedHashSet<>();
        owned.forEach(path -> keep.add(normalize(path)));
        return entries.stream().filter(entry -> !keep.contains(entry))
                .map(entry -> root.resolve(entry).normalize())
                .filter(path -> deletable(root, path)).toList();
    }

    /** Whether a path is a match world directory strictly inside the level directory. */
    static boolean deletable(Path root, Path path) {
        if (path.equals(root) || !path.startsWith(root)) return false;
        Path name = path.getFileName();
        return name != null && MATCH_WORLD.matcher(name.toString()).matches();
    }

    synchronized Set<String> entries() { return Set.copyOf(entries); }

    private static String normalize(String relativePath) { return relativePath.replace('\\', '/'); }

    private void write() {
        try {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), "worlds-", ".tmp");
            try {
                Files.write(temporary, entries);
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            logger.log(Level.WARNING, "Could not update the UHC world journal", failure);
        }
    }
}
