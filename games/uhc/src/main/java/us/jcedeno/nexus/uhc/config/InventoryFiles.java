package us.jcedeno.nexus.uhc.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Reads and writes locally named Paper inventory exports off the server thread. */
public record InventoryFiles(Path directory) {
    private static final String HEADER = "nexus-uhc-inventory-1\n";
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    /** Replaces a named inventory export atomically. */
    public void save(String name, String inventory) {
        Path file = path(name);
        String encoded = HEADER + inventory;
        if (encoded.length() > MAX_BYTES) throw new IllegalArgumentException("Inventory export is too large");
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, "inventory-", ".tmp");
            try {
                Files.writeString(temporary, encoded);
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not export inventory " + name, failure);
        }
    }

    /** Reads the exported data without decoding Paper items on the worker. */
    public String load(String name) {
        try (var input = Files.newInputStream(path(name))) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Inventory export is too large");
            String encoded = new String(bytes, StandardCharsets.US_ASCII);
            if (!encoded.startsWith(HEADER)) throw new IllegalArgumentException("Unrecognized UHC inventory export");
            return encoded.substring(HEADER.length()).strip();
        } catch (NoSuchFileException missing) {
            throw new IllegalArgumentException("Unknown inventory export " + name);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not import inventory " + name, failure);
        }
    }

    private Path path(String name) { return directory.resolve(HostPresets.name(name) + ".inv"); }
}
