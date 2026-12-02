package us.jcedeno.nexus.buildbattle;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.loot.WeightedPool;
import us.jcedeno.nexus.game.loot.WeightedPool.Entry;

/** Weighted theme selection, a bounded recent history, and one changeable ballot per entrant. */
final class ThemeDeck {
    enum Difficulty { EASY, NORMAL, HARD }

    record Theme(String name, String category, Difficulty difficulty, int weight, Set<String> aliases) {
        Theme {
            name = name.strip();
            if (!name.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} '\\-]{0,39}") || normalize(name).length() < 2
                || category.isBlank() || weight < 1 || weight > 1000) {
                throw new IllegalArgumentException("Invalid theme: " + name);
            }
            aliases = aliases.stream().map(ThemeDeck::normalize).filter(value -> !value.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        }

        String key() { return normalize(name); }
        boolean matches(String guess) {
            var normalized = normalize(guess);
            return key().equals(normalized) || aliases.contains(normalized);
        }
    }

    private final List<Theme> themes;
    private final int recentLimit;
    private final List<String> recent;

    ThemeDeck(List<Theme> themes, int recentLimit, List<String> history) {
        this.themes = List.copyOf(themes);
        this.recentLimit = recentLimit;
        this.recent = new ArrayList<>();
        replaceRecent(history);
        if (themes.size() < 3 || themes.stream().map(Theme::key).distinct().count() != themes.size()) {
            throw new IllegalArgumentException("Provide at least three distinct themes");
        }
    }

    static List<Theme> load(ConfigurationSection yaml) {
        var section = yaml.getConfigurationSection("themes");
        if (section == null) throw new IllegalArgumentException("themes.yml is missing its themes section");
        var result = new ArrayList<Theme>();
        for (String id : section.getKeys(false)) {
            var theme = section.getConfigurationSection(id);
            if (theme == null) throw new IllegalArgumentException("Theme requires a mapping: " + id);
            result.add(new Theme(theme.getString("name", ""), theme.getString("category", ""),
                Difficulty.valueOf(theme.getString("difficulty", "").toUpperCase(Locale.ROOT)),
                theme.getInt("weight", 1), Set.copyOf(theme.getStringList("aliases"))));
        }
        return result;
    }

    static List<Theme> custom(String list) {
        if (list.length() > 1200) throw new IllegalArgumentException("Theme list is too long");
        List<Theme> themes = Arrays.stream(list.split("\\|", -1))
            .map(name -> new Theme(name, "custom", Difficulty.NORMAL, 1, Set.of())).toList();
        if (themes.size() > 24) throw new IllegalArgumentException("At most 24 custom themes may be used");
        return themes;
    }

    List<Theme> choices(BuildSettings.Mode mode, boolean custom, int count, RandomGenerator random) {
        List<Theme> eligible = themes.stream().filter(theme -> custom || switch (mode) {
            case PRO -> theme.difficulty == Difficulty.HARD;
            case SOLO, TEAMS -> theme.difficulty != Difficulty.HARD;
            case GUESS -> true;
        }).toList();
        if (eligible.size() < count) throw new IllegalArgumentException("Insufficient themes for " + mode);
        var excluded = new HashSet<>(recent);
        List<Theme> available = eligible.stream().filter(theme -> !excluded.contains(theme.key())).toList();
        for (int index = recent.size() - 1; available.size() < count && index >= 0; index--) {
            excluded.remove(recent.get(index));
            available = eligible.stream().filter(theme -> !excluded.contains(theme.key())).toList();
        }
        return new WeightedPool<>(available.stream().map(theme -> new Entry<>(theme, theme.weight())).toList())
            .drawWithoutReplacement(count, random);
    }

    void replaceRecent(List<String> history) {
        recent.clear();
        recent.addAll(history.stream().map(ThemeDeck::normalize).distinct().limit(recentLimit).toList());
    }

    List<String> played(Theme theme) {
        recent.remove(theme.key());
        recent.addFirst(theme.key());
        while (recent.size() > recentLimit) recent.removeLast();
        return List.copyOf(recent);
    }

    static String normalize(String value) {
        return Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD)
            .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]", "");
    }

    static final class Ballot {
        private final List<Theme> choices;
        private final Map<UUID, Integer> votes = new HashMap<>();

        Ballot(List<Theme> choices) { this.choices = List.copyOf(choices); }

        List<Theme> choices() { return choices; }

        boolean vote(UUID voter, int choice) {
            if (choice < 0 || choice >= choices.size()) return false;
            votes.put(voter, choice);
            return true;
        }

        Theme choose(int voteWeight, RandomGenerator random) {
            var weights = new int[choices.size()];
            Arrays.fill(weights, 1);
            votes.values().forEach(choice -> weights[choice] += voteWeight);
            var entries = new ArrayList<Entry<Theme>>();
            for (int index = 0; index < weights.length; index++) {
                entries.add(new Entry<>(choices.get(index), weights[index]));
            }
            return new WeightedPool<>(entries).draw(random);
        }
    }
}
