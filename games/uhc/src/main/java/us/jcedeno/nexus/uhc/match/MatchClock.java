package us.jcedeno.nexus.uhc.match;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import static us.jcedeno.nexus.uhc.config.Rule.*;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.config.UhcSettings.BorderStep;

/** Emits rules in chronological order even if the server advances over several deadlines. */
public final class MatchClock {
    private final List<Milestone> schedule;
    private int next;
    private long elapsed;

    /** Builds a clock with time measured from the end of scatter. */
    public MatchClock(UhcSettings rules) {
        var events = new ArrayList<Milestone>();
        add(events, rules.number(FINAL_HEAL), Type.FINAL_HEAL);
        add(events, rules.number(PVP), Type.PVP);
        if (rules.enabled(NETHER)) {
            add(events, rules.number(NETHER_CLOSE), Type.NETHER_CLOSE);
        }
        for (BorderStep step : rules.borderSteps()) {
            events.add(new Milestone(step.atSeconds(), Type.BORDER, step));
        }
        add(events, rules.number(MEETUP), Type.MEETUP);
        add(events, rules.number(DEATHMATCH), Type.DEATHMATCH);
        add(events, rules.number(DEADLINE), Type.TIME_LIMIT);
        events.sort(Comparator.comparingInt(Milestone::second));
        schedule = List.copyOf(events);
    }

    private static void add(List<Milestone> events, int seconds, Type event) {
        if (seconds >= 0) {
            events.add(new Milestone(seconds, event, null));
        }
    }

    /** Returns each newly reached milestone exactly once. */
    public List<Milestone> advance(long elapsedTicks) {
        elapsed = Math.max(elapsed, elapsedTicks / 20);
        int start = next;
        while (next < schedule.size() && schedule.get(next).second() <= elapsed) {
            next++;
        }
        return schedule.subList(start, next);
    }

    /** Earliest scheduled event that has yet to occur. */
    public Optional<Milestone> next() {
        return next < schedule.size() ? Optional.of(schedule.get(next)) : Optional.empty();
    }

    /** Every scheduled event that has yet to occur, earliest first. */
    public List<Milestone> upcoming() { return schedule.subList(next, schedule.size()); }

    /** Seconds since the beginning of grace. */
    public long elapsed() { return elapsed; }

    /** Nonnegative seconds until the specified event. */
    public long remaining(int deadline) { return Math.max(0, deadline - elapsed); }

    /** Timed match events. */
    public enum Type { FINAL_HEAL, PVP, NETHER_CLOSE, BORDER, MEETUP, DEATHMATCH, TIME_LIMIT }

    /** A scheduled event and its border parameters when applicable. */
    public record Milestone(int second, Type type, BorderStep border) {}
}
