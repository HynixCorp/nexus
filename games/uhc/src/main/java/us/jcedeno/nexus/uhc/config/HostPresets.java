package us.jcedeno.nexus.uhc.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** Local named rule presets. File operations belong on a worker thread. */
public final class HostPresets {
    private final Path directory;

    public HostPresets(Path directory) { this.directory = directory; }

    /** Normalizes a preset name and rejects path separators. */
    public static String name(String raw) {
        String name = raw.trim().toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("Preset names use 1–32 letters, digits, hyphens or underscores");
        }
        return name;
    }

    /** Saves the complete snapshot atomically, including when replacing a saved preset. */
    public void save(String name, Snapshot snapshot) {
        Path file = file(name);
        var yaml = new YamlConfiguration();
        snapshot.rules().forEach((rule, value) -> yaml.set("rules." + rule.key(), value));
        yaml.set("allowlist", snapshot.allowlist().stream().sorted().toList());
        try {
            Files.createDirectories(directory);
            Path staging = Files.createTempFile(directory, "preset-", ".tmp");
            try {
                yaml.save(staging.toFile());
                Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staging);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not save preset " + name, failure);
        }
    }

    /** Reads a named preset. The caller validates all rules together against capacity. */
    public Snapshot load(String name) {
        Path file = file(name);
        try {
            var yaml = new YamlConfiguration();
            yaml.loadFromString(Files.readString(file));
            var rules = new EnumMap<Rule, String>(Rule.class);
            for (Rule rule : Rule.values()) {
                String value = yaml.getString("rules." + rule.key());
                if (value != null) rules.put(rule, rule.parse(value));
            }
            if (rules.isEmpty()) throw new IllegalArgumentException("Preset has no recognized rules");
            Set<String> allowlist = yaml.getStringList("allowlist").stream().map(HostPresets::whitelistEntry)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            return new Snapshot(rules, allowlist);
        } catch (NoSuchFileException missing) {
            throw new IllegalArgumentException("Unknown preset " + name);
        } catch (InvalidConfigurationException invalid) {
            throw new IllegalArgumentException("Preset contains invalid YAML", invalid);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not load preset " + name, failure);
        }
    }

    /** Lists saved presets in alphabetical order. */
    public List<String> names() {
        try (var files = Files.list(directory)) {
            return files.filter(Files::isRegularFile).map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("[a-z0-9][a-z0-9_-]{0,31}\\.yml"))
                    .map(name -> name.substring(0, name.length() - 4)).sorted().toList();
        } catch (NoSuchFileException missing) {
            return List.of();
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not list UHC presets", failure);
        }
    }

    /** Normalizes a whitelist entry from a command, menu, or preset. */
    public static String whitelistEntry(String raw) {
        String id = raw.trim().toLowerCase(Locale.ROOT);
        if (id.matches("[a-z0-9_]{1,16}")) return id;
        if (id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return id;
        throw new IllegalArgumentException("Enter a Minecraft name or UUID");
    }

    private Path file(String name) { return directory.resolve(name(name) + ".yml"); }

    /** Immutable host settings and whitelist membership. */
    public record Snapshot(Map<Rule, String> rules, Set<String> allowlist) {
        public Snapshot {
            rules = Map.copyOf(rules);
            allowlist = Set.copyOf(allowlist);
        }
    }
}
