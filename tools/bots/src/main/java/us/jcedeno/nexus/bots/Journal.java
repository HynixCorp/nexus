package us.jcedeno.nexus.bots;

import java.util.ArrayDeque;
import java.util.List;
import java.util.regex.Pattern;

/** Bounded packet history with an ordered, non-destructive cursor for each scenario. */
final class Journal {
    record Event(long index, String channel, String text) {}
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private long sequence;

    synchronized long mark() { return sequence; }

    synchronized void add(String channel, String text) {
        if (text.isBlank()) return;
        if (events.size() == 2048) events.removeFirst();
        events.addLast(new Event(++sequence, channel, text));
    }

    synchronized Event find(long after, String channel, Pattern pattern) {
        return events.stream().filter(e -> e.index > after && (channel.equals("any") || channel.equals(e.channel))
            && pattern.matcher(e.text).find()).findFirst().orElse(null);
    }

    synchronized List<Event> recent() { return events.stream().skip(Math.max(0, events.size() - 16)).toList(); }
}
