package us.jcedeno.nexus.lobby;

import java.util.HashSet;
import java.util.Set;
import us.jcedeno.nexus.proto.v1.GetTicketResponse;

/** Main-thread state for one queue session, including RPC and assignment races. */
final class QueueState {
    enum Phase { IDLE, JOINING, QUEUED, LEAVING }

    private Phase phase = Phase.IDLE;
    private GetTicketResponse ticket = GetTicketResponse.getDefaultInstance();
    private final Set<String> assignedWhileJoining = new HashSet<>();
    private String lastAssignment = "";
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
        if (assignedWhileJoining.contains(result.getTicketId())) result = GetTicketResponse.getDefaultInstance();
        assignedWhileJoining.clear();
        set(result);
    }

    void left(boolean success) {
        if (phase != Phase.LEAVING) return;
        set(success ? GetTicketResponse.getDefaultInstance() : ticket);
    }

    boolean assigned(String id) {
        // Invalidate in-flight ticket reads even when this lobby has not seen the player's ticket yet.
        if (id.isEmpty()) return false;
        lastAssignment = id;
        revision++;
        if (phase == Phase.JOINING) assignedWhileJoining.add(id);
        if (!id.equals(ticket.getTicketId())) return false;
        set(GetTicketResponse.getDefaultInstance());
        return true;
    }

    void sync(long requestedRevision, GetTicketResponse result) {
        if (revision != requestedRevision || phase == Phase.JOINING || phase == Phase.LEAVING) return;
        set(!lastAssignment.isEmpty() && lastAssignment.equals(result.getTicketId())
            ? GetTicketResponse.getDefaultInstance() : result);
    }

    private void set(GetTicketResponse result) {
        ticket = result;
        phase = result.getTicketId().isEmpty() ? Phase.IDLE : Phase.QUEUED;
        revision++;
    }
}
