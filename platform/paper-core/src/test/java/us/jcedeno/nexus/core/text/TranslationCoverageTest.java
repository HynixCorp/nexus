package us.jcedeno.nexus.core.text;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class TranslationCoverageTest {
    // Include escaped usage examples and complete tag arguments such as click commands.
    private static final Pattern TOKEN = Pattern.compile("\\\\?<[^<>]+>|\\{[\\w.-]+}");
    private static final Pattern COMMAND = Pattern.compile("(?<![\\w<])/([a-z][a-z0-9_-]*)");

    @Test void validateCatalogs() throws Exception {
        var paths = Arrays.stream(System.getProperty("nexus.catalogs").split(File.pathSeparator)).map(Path::of).toList();
        var english = paths.stream().filter(p -> p.endsWith("en_US.yml")).toList();
        assertThat(english).isNotEmpty();
        for (var path : paths) assertThat(path.resolveSibling("en_US.yml")).exists();
        for (var path : english) {
            var source = read(path);
            for (var locale : MessageLocales.BUNDLES) {
                if (locale.equals("en_US")) continue;
                var translated = path.resolveSibling(locale + ".yml");
                var target = Files.exists(translated) ? read(translated) : Map.<String, String>of();
                var name = path.toString().replaceFirst("^.*?/(?=(?:games|features|platform|servers|proxy|lobby)/)", "")
                    .replace("/src/main/resources", "").replace("/lang/en_US.yml", "");
                System.out.println(coverage(name, locale, source, target));
                for (var entry : target.entrySet()) {
                    String label = name + " " + locale + " " + entry.getKey();
                    assertThat(source).as(label).containsKey(entry.getKey());
                    String original = source.get(entry.getKey());
                    assertThat(tokens(TOKEN, entry.getValue())).as(label).isEqualTo(tokens(TOKEN, original));
                    assertThat(tokens(COMMAND, entry.getValue())).as(label).isEqualTo(tokens(COMMAND, original));
                    assertThat(scopeErrors(entry.getValue())).as(label).isEqualTo(scopeErrors(original));
                }
            }
        }
    }

    private static String coverage(String name, String locale, Map<String, String> source, Map<String, String> target) {
        var missing = new TreeSet<>(source.keySet());
        missing.removeAll(target.keySet());
        return "%s %s %d/%d%s".formatted(name, locale, target.size(), source.size(),
            missing.isEmpty() ? "" : " WARNING missing " + String.join(", ", missing));
    }

    @Test void warnsAboutMissingAndEmptyCatalogs() {
        var source = Map.of("menu.name", "Shop", "menu.open", "Open");
        assertThat(coverage("lobby", "es_ES", source, Map.of("menu.name", "Tienda")))
            .isEqualTo("lobby es_ES 1/2 WARNING missing menu.open");
        assertThat(coverage("lobby", "fr_FR", source, Map.of()))
            .isEqualTo("lobby fr_FR 0/2 WARNING missing menu.name, menu.open");
    }

    @Test void detectsCrossedMarkupAndKeepsRepeatedParameters() {
        assertThat(scopeErrors("<red><bold><count></bold></red>")).isEmpty();
        assertThat(scopeErrors("<red><bold><count></red></bold>")).isNotEmpty();
        assertThat(tokens(TOKEN, "<player> {count} <player>")).containsExactly("<player>", "<player>", "{count}");
    }

    private static Map<String, String> read(Path file) throws Exception {
        var yaml = new YamlConfiguration();
        try (var reader = Files.newBufferedReader(file)) { yaml.load(reader); }
        var result = new TreeMap<String, String>();
        yaml.getValues(true).forEach((key, value) -> {
            if (value instanceof ConfigurationSection) return;
            assertThat(value).as(file + " " + key).isInstanceOf(String.class);
            result.put(key, (String) value);
        });
        return result;
    }

    private static List<String> tokens(Pattern pattern, String value) {
        return pattern.matcher(value).results().map(m -> m.group()).sorted().toList();
    }

    // Legacy colors may be implicitly closed. Track the styles with explicit closing tags.
    static List<String> scopeErrors(String text) {
        var tokens = TOKEN.matcher(text).results().map(m -> m.group()).toList();
        var pending = new ArrayDeque<String>();
        var errors = new ArrayList<String>();
        for (var token : tokens) {
            if (!token.startsWith("<")) continue;
            if (token.startsWith("</")) {
                var name = token.substring(2, token.length() - 1);
                if (pending.isEmpty() || !pending.pop().equals(name)) errors.add(token);
            } else {
                String name = token.substring(1, token.length() - 1).split(":", 2)[0];
                if (tokens.contains("</" + name + ">")) pending.push(name);
            }
        }
        errors.addAll(pending);
        return errors;
    }
}
