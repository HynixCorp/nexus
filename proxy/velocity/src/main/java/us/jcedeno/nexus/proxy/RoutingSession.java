package us.jcedeno.nexus.proxy;

import java.util.HashSet;
import java.util.Set;

/** Tracks decisions for one login. Old ticket deliveries cannot supersede a newer player choice. */
final class RoutingSession {
    private long generation;
    private String activeTicket = "";
    private String activeServer = "";
    private boolean retryable;
    private final Set<String> seenTickets = new HashSet<>();

    long generation() { return generation; }

    long begin() {
        activeTicket = "";
        activeServer = "";
        retryable = false;
        return ++generation;
    }

    long beginTransfer(String ticket, String server) {
        if (ticket.isEmpty()) return begin();
        if (!seenTickets.add(ticket)) {
            if (!ticket.equals(activeTicket) || server.equals(activeServer) && !retryable) return 0;
        }
        // A reservation can expire with only part of the party connected. The
        // matchmaker reuses the ticket when it assigns the party a new server.
        activeTicket = ticket;
        activeServer = server;
        retryable = false;
        return ++generation;
    }

    boolean current(long intent) { return intent == generation; }

    void retry(long intent, String ticket) {
        if (current(intent) && activeTicket.equals(ticket)) retryable = true;
    }
}
