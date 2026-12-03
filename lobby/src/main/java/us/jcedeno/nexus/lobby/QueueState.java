package us.jcedeno.nexus.lobby;

import java.util.LinkedHashSet;
import us.jcedeno.nexus.proto.v1.GetTicketResponse;

/** Main-thread state for one queue session, including RPC and assignment races. */
final class QueueState {
    enum Phase { IDLE, JOINING, QUEUED, LEAVING }

    private Phase phase = Phase.IDLE;
    private GetTicketResponse ticket = GetTicketResponse.getDefaultInstance();
    private final LinkedHashSet<String> assignments = new LinkedHashSet<>();
    private long revision;

    Phase phase() { return phase; }
    GetTicketResponse ticket() { return ticket; }
    long revision() { return revision; }

    boolean join() {
        if (phase != Phase.IDLE) return false;
        phase = Phase.JOINING;
        revision++;
        return true;
    }

    boolean leave() {
        if (phase != Phase.QUEUED) return false;
        phase = Phase.LEAVING;
        revision++;
        return true;
    }

    void joined(GetTicketResponse result) {
        if (phase != Phase.JOINING) return;
        if (assignments.contains(result.getTicketId())) result = GetTicketResponse.getDefaultInstance();
        set(result);
    }

    void left(boolean success) {
        if (phase != Phase.LEAVING) return;
        set(success ? GetTicketResponse.getDefaultInstance() : ticket);
    }

    boolean assigned(String id) {
        // Invalidate in-flight ticket reads even when this lobby has not seen the player's ticket yet.
        if (id.isEmpty()) return false;
        if (assignments.add(id) && assignments.size() > 16) assignments.removeFirst();
        revision++;
        if (!id.equals(ticket.getTicketId())) return false;
        set(GetTicketResponse.getDefaultInstance());
        return true;
    }

    void sync(long requestedRevision, GetTicketResponse result) {
        if (revision != requestedRevision || phase == Phase.JOINING || phase == Phase.LEAVING) return;
        // The matchmaker reuses a ticket ID after a failed transfer. A fresh positive
        // queue position is authoritative even if this connection saw its first assignment.
        if (result.getPosition() > 0) assignments.remove(result.getTicketId());
        set(assignments.contains(result.getTicketId()) ? GetTicketResponse.getDefaultInstance() : result);
    }

    private void set(GetTicketResponse result) {
        ticket = result;
        phase = result.getTicketId().isEmpty() ? Phase.IDLE : Phase.QUEUED;
        revision++;
    }
}
