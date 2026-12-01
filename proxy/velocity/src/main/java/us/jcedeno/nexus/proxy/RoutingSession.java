package us.jcedeno.nexus.proxy;

import java.util.HashSet;
import java.util.Set;

/** Tracks decisions for one login. Old ticket deliveries cannot supersede a newer player choice. */
final class RoutingSession {
    private long generation;
    private String retryableTicket;
    private final Set<String> seenTickets = new HashSet<>();

    long generation() { return generation; }

    long begin() {
        retryableTicket = null;
        return ++generation;
    }

    long beginTransfer(String ticket) {
        if (!ticket.isEmpty() && !seenTickets.add(ticket) && !ticket.equals(retryableTicket)) return 0;
        return begin();
    }

    boolean current(long intent) { return intent == generation; }

    void retry(long intent, String ticket) {
        if (current(intent)) retryableTicket = ticket;
    }
}
