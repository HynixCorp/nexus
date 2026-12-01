package us.jcedeno.nexus.skywars;

import java.util.List;
import java.util.Optional;

/** Match-clock events. Advancing past several deadlines delivers each event exactly once, in order. */
final class EventTimeline {
    enum Event {
        FIRST_REFILL("refill"),
        SECOND_REFILL("refill"),
        SUDDEN_DEATH("sudden-death"),
        TIME_LIMIT("time-limit");

        final String messageKey;

        Event(String messageKey) {
            this.messageKey = messageKey;
        }
    }

    record Scheduled(Event event, long tick) {
        long secondsRemaining(long elapsedTicks) {
            return Math.ceilDiv(Math.max(0, tick - elapsedTicks), 20);
        }
    }

    private final List<Scheduled> schedule;
    private int cursor;

    EventTimeline(int firstRefillSeconds, int secondRefillSeconds, int suddenDeathSeconds, int timeLimitSeconds) {
        if (firstRefillSeconds < 1 || firstRefillSeconds >= secondRefillSeconds
            || secondRefillSeconds >= suddenDeathSeconds || suddenDeathSeconds >= timeLimitSeconds) {
            throw new IllegalArgumentException("Match events must be scheduled in strictly increasing order");
        }
        schedule = List.of(
            new Scheduled(Event.FIRST_REFILL, firstRefillSeconds * 20L),
            new Scheduled(Event.SECOND_REFILL, secondRefillSeconds * 20L),
            new Scheduled(Event.SUDDEN_DEATH, suddenDeathSeconds * 20L),
            new Scheduled(Event.TIME_LIMIT, timeLimitSeconds * 20L));
    }

    Optional<Scheduled> next() {
        return cursor < schedule.size() ? Optional.of(schedule.get(cursor)) : Optional.empty();
    }

    List<Scheduled> advance(long tick) {
        int first = cursor;
        while (cursor < schedule.size() && schedule.get(cursor).tick() <= tick) {
            cursor++;
        }
        return schedule.subList(first, cursor);
    }
}
