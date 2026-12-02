package us.jcedeno.nexus.buildbattle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import org.bukkit.plugin.Plugin;

/** Stores recent built-in themes on this server's data volume. */
final class ThemeHistory {
    private final Plugin plugin;
    private final Path file;
    private CompletableFuture<Void> pending = CompletableFuture.completedFuture(null);

    ThemeHistory(Plugin plugin) {
        this.plugin = plugin;
        file = plugin.getDataFolder().toPath().resolve("recent-themes.txt");
    }

    List<String> read() {
        try {
            if (Files.isRegularFile(file) && Files.size(file) <= 8192) return Files.readAllLines(file);
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not load recently played Build Battle themes", error);
        }
        return List.of();
    }

    void write(List<String> themes) {
        pending = pending.thenRunAsync(() -> {
            Path temporary = file.resolveSibling("recent-themes.tmp");
            try {
                Files.write(temporary, themes, StandardCharsets.UTF_8);
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException error) {
                plugin.getLogger().log(Level.WARNING, "Could not save recently played Build Battle themes", error);
            }
        });
    }
}
