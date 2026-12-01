package us.jcedeno.nexus.uhc.ui;

import static us.jcedeno.nexus.uhc.config.Rule.ANNOUNCEMENTS;
import static us.jcedeno.nexus.uhc.config.Rule.MEETUP;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import net.kyori.adventure.key.InvalidKeyException;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.match.MatchClock;

/**
 * Event-style announcements: chat warnings ahead of each milestone, plus optional titles and sounds for the
 * countdown, milestones and the result. Sounds come from {@code announcements.sounds} in the plugin config.
 */
public final class Announcer {
    private static final Title.Times SHORT = Title.Times.times(Duration.ZERO, Duration.ofMillis(1100), Duration.ofMillis(200));
    private static final Title.Times LONG = Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofMillis(750));
    private final UhcText text;
    private final Supplier<UhcSettings> rules;
    private final Map<Cue, Sound> sounds = new EnumMap<>(Cue.class);

    /** Reads the configured cues. An unknown or blank sound key silences that cue. */
    public Announcer(ConfigurationSection config, UhcText text, Supplier<UhcSettings> rules, Logger logger) {
        this.text = text;
        this.rules = rules;
        for (Cue cue : Cue.values()) {
            String path = "announcements.sounds." + cue.name().toLowerCase(Locale.ROOT);
            // No explicit fallbacks: a config.yml saved by an older build inherits the bundled cues.
            String key = config.getString(path + ".key");
            if (key == null || key.isBlank()) continue;
            try {
                sounds.put(cue, Sound.sound(Key.key(key), Sound.Source.MASTER,
                        (float) Math.clamp(setting(config, path + ".volume"), 0, 4),
                        (float) Math.clamp(setting(config, path + ".pitch"), 0.5, 2)));
            } catch (InvalidKeyException invalid) {
                logger.warning("Ignoring invalid sound key at " + path + ": " + key);
            }
        }
    }

    private static double setting(ConfigurationSection config, String path) {
        return config.contains(path) ? config.getDouble(path) : 1;
    }

    /** Titles the last seconds of the lobby countdown. */
    public void countdown(long seconds) {
        if (seconds < 1 || seconds > 5 || !titles()) return;
        everyone(player -> {
            player.showTitle(Title.title(text.get(player, "announce.countdown-title", "time", seconds),
                    Component.empty(), SHORT));
            play(player, Cue.COUNTDOWN);
        });
    }

    /** Marks the end of scatter. */
    public void started(int pvpSeconds) {
        if (!titles()) return;
        everyone(player -> {
            player.showTitle(Title.title(text.get(player, "announce.start-title"),
                    text.get(player, "announce.start-subtitle", "time", duration(player, pvpSeconds)), LONG));
            play(player, Cue.START);
        });
    }

    /** Warns in chat when any upcoming milestone is exactly one configured interval away. */
    public void warn(List<MatchClock.Milestone> upcoming, long elapsedSeconds) {
        var warnings = rules.get().warningSeconds();
        if (warnings.isEmpty()) return;
        for (MatchClock.Milestone milestone : upcoming) {
            long remaining = milestone.second() - elapsedSeconds;
            if (remaining > Integer.MAX_VALUE || !warnings.contains((int) remaining) || finalShrink(milestone)) continue;
            String key = milestoneKey(milestone.type());
            everyone(player -> {
                text.send(player, "announce.warning", "milestone", text.get(player, "milestone." + key),
                        "time", duration(player, remaining));
                if (titles()) play(player, Cue.WARNING);
            });
        }
    }

    /** The final shrink begins with meetup, which announces both. */
    private boolean finalShrink(MatchClock.Milestone milestone) {
        return milestone.type() == MatchClock.Type.BORDER && milestone.second() == rules.get().number(MEETUP);
    }

    /** Shows the title for a milestone that has just taken effect. */
    public void reached(MatchClock.Milestone milestone) {
        MatchClock.Type type = milestone.type();
        if (!titles() || type == MatchClock.Type.TIME_LIMIT || finalShrink(milestone)) return;
        String key = milestoneKey(type);
        everyone(player -> {
            player.showTitle(Title.title(text.get(player, "announce.title." + key),
                    text.get(player, "announce.subtitle." + key), LONG));
            play(player, Cue.MILESTONE);
        });
    }

    /** Shows the final result to everyone still connected. */
    public void result(List<String> winners) {
        if (!titles()) return;
        everyone(player -> {
            if (winners.isEmpty()) {
                player.showTitle(Title.title(text.get(player, "announce.draw-title"), Component.empty(), LONG));
            } else {
                player.showTitle(Title.title(text.get(player, "announce.winner-title"),
                        text.get(player, "announce.winner-subtitle", "players", summary(winners)), LONG));
            }
            play(player, Cue.RESULT);
        });
    }

    /** Keeps a large winning team readable in a subtitle. */
    static String summary(List<String> names) {
        if (names.size() <= 4) return String.join(", ", names);
        return String.join(", ", names.subList(0, 3)) + " +" + (names.size() - 3);
    }

    private Component duration(Player viewer, long seconds) {
        boolean minutes = seconds >= 60 && seconds % 60 == 0;
        long count = minutes ? seconds / 60 : seconds;
        return text.get(viewer, "announce.unit." + (minutes ? "minute" : "second") + (count == 1 ? "" : "s"), "count", count);
    }

    private static String milestoneKey(MatchClock.Type type) {
        return type.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private boolean titles() { return rules.get().enabled(ANNOUNCEMENTS); }

    private void play(Player player, Cue cue) {
        Sound sound = sounds.get(cue);
        if (sound != null) player.playSound(sound, Sound.Emitter.self());
    }

    private static void everyone(Consumer<Player> action) { Bukkit.getOnlinePlayers().forEach(action); }

    private enum Cue { COUNTDOWN, START, WARNING, MILESTONE, RESULT }
}
