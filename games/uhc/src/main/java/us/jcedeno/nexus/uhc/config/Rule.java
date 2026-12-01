package us.jcedeno.nexus.uhc.config;

import java.util.Locale;

/** Settings schema shared by the YAML loader, server overrides and host editor. */
public enum Rule {
    TEAM_MODE("team-mode", "Team mode", "ffa|random|chosen|red-vs-blue"),
    TEAM_SIZE("team-size", "Team size", 2, 10),
    MAX_PLAYERS("max-players", "Maximum players", 2, 300),
    MIN_PLAYERS("min-players", "Minimum players", 1, 300),
    AUTO_START("auto-start", "Auto-start when enough players join"),
    COUNTDOWN("countdown-seconds", "Countdown (seconds)", 0, 600),
    FRIENDLY_FIRE("friendly-fire", "Friendly fire"),
    PRACTICE("practice", "Lobby practice arena"),
    APPLES("apple-rate", "Apple drop chance (%)", 0, 100),
    FLINT("flint-rate", "Flint drop chance (%)", 0, 100),
    FINAL_HEAL("final-heal-seconds", "Final heal (seconds)", -1, 86400),
    PVP("pvp-seconds", "PvP (seconds)", 0, 86400),
    BORDER_START("border-start-size", "Starting border (diameter)", 32, 6000),
    BORDER_SCHEDULE("border-schedule", "Border steps (time:size:duration)", ""),
    BORDER_FINAL("border-final-size", "Final border (diameter)", 10, 6000),
    BORDER_SPEED("border-final-shrink-seconds", "Final shrink duration (seconds)", 0, 14400),
    BORDER_DAMAGE("border-damage-per-block", "Border damage per block", 0, 40),
    MEETUP("meetup-seconds", "Meetup (seconds)", 0, 86400),
    DEATHMATCH("deathmatch-seconds", "Deathmatch (seconds, -1 disables)", -1, 86400),
    DEADLINE("match-limit-seconds", "Match time limit (seconds)", 1, 172800),
    NETHER("nether", "Nether"),
    NETHER_CLOSE("nether-close-seconds", "Nether closes (seconds, -1 disables)", -1, 86400),
    END("end", "End"),
    HORSES("horses", "Horse riding"),
    BEDS("beds", "Bed use"),
    TRIDENTS("tridents", "Trident use"),
    TRADING("villager-trading", "Villager trading"),
    ITEM_BURNING("item-burning", "Dropped items burn"),
    POTIONS("potions", "Potion brewing and use"),
    POTION_TIER("potion-max-tier", "Maximum brewed potion tier", 1, 5),
    STRENGTH("strength", "Strength effect"),
    ABSORPTION("absorption", "Absorption effect"),
    HEADS("golden-heads", "Golden heads"),
    HEAD_POLE("head-on-pole", "Place heads on poles"),
    HEAD_HEAL("golden-head-hearts", "Golden head healing (hearts)", 1, 20),
    NATURAL_REGEN("natural-regeneration", "Natural regeneration"),
    STATELESS("statless", "Statless match"),
    SEED("seed", "World seed (blank for random)", ""),
    SEED_BLACKLIST("seed-blacklist", "Blocked seeds (comma-separated)", ""),
    PREGEN("pregen", "Pregenerate match chunks"),
    PREGEN_IN_FLIGHT("pregen-concurrency", "Concurrent chunk requests", 1, 32),
    PREGEN_MSPT("pregen-max-mspt", "Pregeneration MSPT limit", 10, 150),
    CENTER_RADIUS("center-clear-radius", "Center clearing radius", 0, 64),
    SCATTER_DISTANCE("scatter-min-distance", "Distance between teams", 1, 1000),
    SCATTER_ATTEMPTS("scatter-attempts", "Scatter attempts per team", 16, 512),
    SCATTER_RATE("scatter-per-tick", "Teleports per tick", 1, 32),
    LATE_JOIN("late-join-seconds", "Late join window (seconds)", 0, 86400),
    DQ("disconnect-dq-seconds", "Offline disqualification (seconds)", 1, 7200),
    BODY("combat-log-body", "Combat log bodies"),
    CHECKPOINT("checkpoint-seconds", "Recovery checkpoint interval (seconds)", 5, 300),
    RESUME_ATTEMPTS("resume-attempts", "Crash recovery attempts (0 disables resume)", 0, 10),
    BACKPACKS("backpacks", "Team backpacks"),
    WHITELIST("whitelist", "Whitelist at boot"),
    ORE_ALERT("ore-alert-count", "Diamond alert threshold", 1, 64),
    ORE_WINDOW("ore-alert-window-seconds", "Diamond alert window (seconds)", 1, 1800),
    END_DELAY("end-delay-seconds", "Ending duration (seconds)", 1, 300),
    ANNOUNCEMENTS("announcement-titles", "Titles and sounds for milestones"),
    WARNINGS("milestone-warning-seconds", "Milestone warnings (seconds before, comma-separated)", ""),
    SLOW_TICK("slow-tick-log-millis", "Log UHC ticks slower than (ms, 0 disables)", 0, 1000),
    STAFF_RADIUS("staff-near-radius", "Staff proximity radius (blocks)", 8, 512),
    SCENARIOS("scenarios", "Scenarios (comma-separated IDs)", "");

    private final String key;
    private final String label;
    private final int minimum;
    private final int maximum;
    private final String choices;
    private final Kind kind;

    Rule(String key, String label) {
        this(key, label, 0, 0, "", Kind.BOOLEAN);
    }

    Rule(String key, String label, int minimum, int maximum) {
        this(key, label, minimum, maximum, "", Kind.NUMBER);
    }

    Rule(String key, String label, String choices) {
        this(key, label, 0, 0, choices, choices.isEmpty() ? Kind.TEXT : Kind.CHOICE);
    }

    Rule(String key, String label, int minimum, int maximum, String choices, Kind kind) {
        this.key = key;
        this.label = label;
        this.minimum = minimum;
        this.maximum = maximum;
        this.choices = choices;
        this.kind = kind;
    }

    /** The YAML path and suffix of the server settings key. */
    public String key() { return key; }

    /** Human-readable rule name in the editor. */
    public String label() { return label; }

    /** Whether a click can flip the rule immediately. */
    public boolean isToggle() { return kind == Kind.BOOLEAN; }

    /** Parses a single value, without evaluating its relationship to other rules. */
    public String parse(String raw) {
        String value = raw.trim();
        return switch (kind) {
            case TEXT -> {
                if (value.length() > 2048) throw new IllegalArgumentException(label + " (maximum 2048 characters)");
                yield value;
            }
            case CHOICE -> {
                String lower = value.toLowerCase(Locale.ROOT);
                if (!java.util.List.of(choices.split("\\|")).contains(lower)) {
                    throw new IllegalArgumentException(label + " (" + choices.replace('|', '/') + ")");
                }
                yield lower;
            }
            case BOOLEAN -> {
                if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
                    throw new IllegalArgumentException(label + " (true/false)");
                }
                yield value.toLowerCase(Locale.ROOT);
            }
            case NUMBER -> {
                try {
                    int number = Integer.parseInt(value);
                    if (number >= minimum && number <= maximum) {
                        yield Integer.toString(number);
                    }
                } catch (NumberFormatException ignored) {
                    // The same validation message covers malformed and out-of-range numbers.
                }
                throw new IllegalArgumentException(label + " (" + minimum + "–" + maximum + ")");
            }
        };
    }

    private enum Kind { BOOLEAN, NUMBER, TEXT, CHOICE }
}
