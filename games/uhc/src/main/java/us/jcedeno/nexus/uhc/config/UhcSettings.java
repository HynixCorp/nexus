package us.jcedeno.nexus.uhc.config;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.bukkit.configuration.Configuration;

/** Validated, immutable snapshot of the rules. */
public final class UhcSettings {
    private final Map<Rule, String> values;
    private final int capacity;
    private final List<BorderStep> borderSteps;
    private final Set<Long> blockedSeeds;
    private final Set<Integer> warningSeconds;
    private final int[] numbers = new int[Rule.values().length];
    private final boolean[] numeric = new boolean[Rule.values().length];
    private final boolean[] flags = new boolean[Rule.values().length];
    private final TeamMode teamMode;

    private UhcSettings(Map<Rule, String> values, int capacity) {
        this.values = Map.copyOf(values);
        this.capacity = capacity;
        // Event handlers read rules on every hit, break and move. Parse each value once.
        for (Rule rule : Rule.values()) {
            String value = this.values.get(rule);
            flags[rule.ordinal()] = Boolean.parseBoolean(value);
            try {
                numbers[rule.ordinal()] = Integer.parseInt(value);
                numeric[rule.ordinal()] = true;
            } catch (NumberFormatException text) {
                numeric[rule.ordinal()] = false;
            }
        }
        teamMode = TeamMode.valueOf(value(TEAM_MODE).replace('-', '_').toUpperCase(Locale.ROOT));
        if (number(MIN_PLAYERS) > maxPlayers()) {
            throw new IllegalArgumentException("Minimum players exceeds effective capacity (" + maxPlayers() + ")");
        }
        if (number(PVP) > number(MEETUP) || number(MEETUP) >= number(DEADLINE)) {
            throw new IllegalArgumentException("PvP ≤ meetup < match time limit");
        }
        int deathmatch = number(DEATHMATCH);
        if (deathmatch >= 0 && (deathmatch < number(MEETUP) || deathmatch >= number(DEADLINE))) {
            throw new IllegalArgumentException("Meetup ≤ deathmatch < match time limit");
        }
        if ((long) number(MEETUP) + number(BORDER_SPEED) > number(DEADLINE)
                || (deathmatch >= 0 && number(MEETUP) + number(BORDER_SPEED) > deathmatch)) {
            throw new IllegalArgumentException("Final shrink must finish by deathmatch or the time limit");
        }
        if (number(CENTER_RADIUS) * 2 + 4 >= number(BORDER_START)) {
            throw new IllegalArgumentException("Center clearing must fit inside the starting border");
        }
        borderSteps = parseBorder(values.get(BORDER_SCHEDULE), number(BORDER_START), number(BORDER_FINAL),
                number(MEETUP), number(BORDER_SPEED));
        warningSeconds = parseWarnings(values.get(WARNINGS));
        blockedSeeds = parseSeeds(values.get(SEED_BLACKLIST));
        if (seed().isPresent() && blockedSeeds.contains(seed().getAsLong())) {
            throw new IllegalArgumentException("World seed is blocked");
        }
    }

    /** Applies bundled/file defaults, the queue mode and then platform settings as a validated batch. */
    public static UhcSettings load(Configuration config, Map<String, String> overrides, int serverCapacity,
                                   Consumer<String> warn) {
        return load(config, overrides, serverCapacity, false, warn);
    }

    /** Loads event rules with public autostart as the default for managed official servers. */
    public static UhcSettings load(Configuration config, Map<String, String> overrides, int serverCapacity,
                                   boolean official, Consumer<String> warn) {
        int capacity = serverCapacity > 0 ? Math.max(2, serverCapacity) : 300;
        var defaults = new EnumMap<Rule, String>(Rule.class);
        for (Rule rule : Rule.values()) {
            String bundled = config.getDefaults() == null ? null : config.getDefaults().getString(rule.key());
            if (rule == AUTO_START && bundled == null) bundled = Boolean.toString(official);
            String raw = config.getString(rule.key(), bundled);
            try {
                defaults.put(rule, rule.parse(raw == null ? "" : raw));
            } catch (IllegalArgumentException invalid) {
                if (bundled == null) {
                    throw invalid;
                }
                warn.accept("Invalid config.yml rule " + rule.key() + ": " + invalid.getMessage());
                defaults.put(rule, rule.parse(bundled));
            }
        }
        constrainMinimum(defaults, capacity);
        UhcSettings baseline = new UhcSettings(defaults, capacity);
        var merged = new EnumMap<>(defaults);
        String mode = overrides.getOrDefault("game.mode", "");
        applyMode(merged, mode);
        if (mode.equalsIgnoreCase("modern")) {
            merged.put(SCENARIOS, SCENARIOS.parse(config.getString("modern-scenarios", "")));
        }
        for (Rule rule : Rule.values()) {
            String raw = overrides.get("uhc." + rule.key());
            if (raw != null) {
                try {
                    merged.put(rule, rule.parse(raw));
                } catch (IllegalArgumentException invalid) {
                    warn.accept("Invalid uhc." + rule.key() + ": " + invalid.getMessage());
                }
            }
        }
        if (!overrides.containsKey("uhc." + MIN_PLAYERS.key())) {
            constrainMinimum(merged, capacity);
        }
        try {
            return new UhcSettings(merged, capacity);
        } catch (IllegalArgumentException invalid) {
            warn.accept("Incompatible server rules: " + invalid.getMessage());
            return baseline;
        }
    }

    private static void constrainMinimum(Map<Rule, String> values, int capacity) {
        int max = Math.min(capacity, Integer.parseInt(values.get(MAX_PLAYERS)));
        values.computeIfPresent(MIN_PLAYERS, (key, value) -> Integer.toString(Math.min(Integer.parseInt(value), max)));
    }

    private static void applyMode(Map<Rule, String> values, String raw) {
        String mode = raw.toLowerCase(Locale.ROOT);
        switch (mode) {
            case "solo", "ffa", "modern" -> values.put(TEAM_MODE, "ffa");
            case "red-vs-blue" -> values.put(TEAM_MODE, "red-vs-blue");
            case "duos", "doubles", "trios", "squads" -> {
                values.put(TEAM_MODE, "random");
                values.put(TEAM_SIZE, switch (mode) {
                    case "trios" -> "3";
                    case "squads" -> "4";
                    default -> "2";
                });
            }
            default -> {
                if (mode.matches("(teams-|to)([2-9]|10)")) {
                    values.put(TEAM_MODE, "random");
                    values.put(TEAM_SIZE, mode.replaceFirst("^(teams-|to)", ""));
                }
            }
        }
    }

    /** Returns the edited snapshot or throws with the violated rule. */
    public UhcSettings edit(Rule rule, String value) {
        return edit(Map.of(rule, value));
    }

    /** Applies interdependent rule values together before validating the resulting schedule. */
    public UhcSettings edit(Map<Rule, String> changes) {
        var edited = new EnumMap<Rule, String>(Rule.class);
        edited.putAll(values);
        changes.forEach((rule, value) -> edited.put(rule, rule.parse(value)));
        return new UhcSettings(edited, capacity);
    }

    /** The normalized form shown to players and accepted by the editor. */
    public String value(Rule rule) { return values.get(rule); }

    /** Reads an integer rule. */
    public int number(Rule rule) {
        if (!numeric[rule.ordinal()]) throw new NumberFormatException(rule.key() + " is not a number");
        return numbers[rule.ordinal()];
    }

    /** Reads a boolean rule. */
    public boolean enabled(Rule rule) { return flags[rule.ordinal()]; }

    /** Player limit capped at the capacity provisioned by the platform. */
    public int maxPlayers() { return Math.min(capacity, number(MAX_PLAYERS)); }

    /** Selected team mode. */
    public TeamMode teamMode() { return teamMode; }

    /** Effective limit of one team, including Red vs Blue sides. */
    public int teamSize() {
        return switch (teamMode()) {
            case FFA -> 1;
            case RED_VS_BLUE -> (maxPlayers() + 1) / 2;
            default -> number(TEAM_SIZE);
        };
    }

    /** The mode recorded in match results. */
    public String modeId() {
        return switch (teamMode()) {
            case FFA -> "solo";
            case RED_VS_BLUE -> "red-vs-blue";
            default -> "teams-" + teamSize();
        };
    }

    /** Border updates, including the final shrink at meetup. */
    public List<BorderStep> borderSteps() { return borderSteps; }

    /** Lead times, in seconds, at which an upcoming milestone is announced in chat. */
    public Set<Integer> warningSeconds() { return warningSeconds; }

    private static Set<Integer> parseWarnings(String raw) {
        Set<Integer> seconds = new HashSet<>();
        if (!raw.isBlank()) {
            for (String entry : raw.split(",", -1)) {
                try {
                    int value = Integer.parseInt(entry.trim());
                    if (value < 1 || value > 3600) throw new NumberFormatException();
                    seconds.add(value);
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("Milestone warnings are seconds from 1 to 3600 separated by commas");
                }
            }
        }
        if (seconds.size() > 24) throw new IllegalArgumentException("At most 24 milestone warnings are supported");
        return Set.copyOf(seconds);
    }

    /** Selects an explicit seed or a new random seed outside the blacklist. */
    public long worldSeed() {
        OptionalLong configured = seed();
        if (configured.isPresent()) {
            return configured.getAsLong();
        }
        long next;
        do {
            next = ThreadLocalRandom.current().nextLong();
        } while (blockedSeeds.contains(next));
        return next;
    }

    private OptionalLong seed() {
        if (value(SEED).isBlank()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(value(SEED)));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("World seed must be a signed 64-bit integer");
        }
    }

    private static Set<Long> parseSeeds(String raw) {
        Set<Long> seeds = new HashSet<>();
        if (!raw.isBlank()) {
            for (String entry : raw.split(",", -1)) {
                try {
                    seeds.add(Long.parseLong(entry.trim()));
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("Blocked seeds must be signed 64-bit integers separated by commas");
                }
            }
        }
        return Set.copyOf(seeds);
    }

    private static List<BorderStep> parseBorder(String raw, int initial, int target, int meetup, int finalDuration) {
        var steps = new ArrayList<BorderStep>();
        int diameter = initial;
        int endAt = 0;
        int startsAt = -1;
        if (!raw.isBlank()) {
            for (String entry : raw.split(",", -1)) {
                String[] parts = entry.trim().split(":", -1);
                if (parts.length != 3) {
                    throw new IllegalArgumentException("Border steps use time:diameter:duration");
                }
                try {
                    int start = Integer.parseInt(parts[0].trim());
                    int size = Integer.parseInt(parts[1].trim());
                    int duration = Integer.parseInt(parts[2].trim());
                    if (start <= startsAt || start < endAt || start >= meetup || duration < 0
                            || (long) start + duration > meetup || size < target || size >= diameter) {
                        throw new IllegalArgumentException("Border steps must shrink in order, fit before meetup and end at or above the final size");
                    }
                    steps.add(new BorderStep(start, size, duration));
                    startsAt = start;
                    endAt = start + duration;
                    diameter = size;
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("Border steps use integer time:diameter:duration values");
                }
            }
        }
        if (target > diameter) {
            throw new IllegalArgumentException("Final border exceeds the last diameter");
        }
        steps.add(new BorderStep(meetup, target, finalDuration));
        return List.copyOf(steps);
    }

    /** Supported team formation modes. */
    public enum TeamMode { FFA, RANDOM, CHOSEN, RED_VS_BLUE }

    /** One border transition at a time relative to the start of grace. */
    public record BorderStep(int atSeconds, int diameter, int durationSeconds) {}
}
