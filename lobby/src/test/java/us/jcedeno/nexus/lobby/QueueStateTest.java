package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.lobby.QueueState.Phase.*;

import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.GetTicketResponse;

class QueueStateTest {
    private static final GetTicketResponse TICKET = GetTicketResponse.newBuilder()
        .setTicketId("my-ticket").setGameType("uhc").setMode("duos").setPosition(4).build();

    @Test
    void serializesConcurrentClicksAndRetainsTicketWhenDequeueFails() {
        var queue = new QueueState();
        assertThat(queue.join()).isTrue();
        assertThat(queue.join()).isFalse();
        assertThat(queue.leave()).isFalse();
        queue.joined(TICKET);
        assertThat(queue.phase()).isEqualTo(QUEUED);
        assertThat(queue.leave()).isTrue();
        assertThat(queue.leave()).isFalse();
        queue.left(false);
        assertThat(queue.ticket()).isEqualTo(TICKET);
        assertThat(queue.leave()).isTrue();
        queue.left(true);
        assertThat(queue.phase()).isEqualTo(IDLE);
    }

    @Test
    void anAssignmentThatBeatsEnqueueCompletionLeavesNoTicketToCancel() {
        var queue = new QueueState();
        queue.join();
        queue.assigned(TICKET.getTicketId());
        queue.joined(TICKET);
        assertThat(queue.phase()).isEqualTo(IDLE);
        queue.assigned("older-ticket");
        queue.sync(queue.revision(), TICKET.toBuilder().setPosition(0).build());
        assertThat(queue.phase()).isEqualTo(IDLE);
    }

    @Test
    void aDelayedAssignmentForAnEarlierQueueDoesNotDiscardANewTicket() {
        var queue = new QueueState();
        queue.join();
        queue.assigned("earlier-ticket");
        queue.joined(TICKET);
        queue.assigned("other-ticket");
        assertThat(queue.ticket()).isEqualTo(TICKET);
    }

    @Test
    void anAssignmentDuringDequeueWinsOverTheRpcFailureAndOldPoll() {
        var queue = new QueueState();
        long initial = queue.revision();
        queue.sync(initial, TICKET);
        assertThat(queue.phase()).isEqualTo(QUEUED);
        long stale = queue.revision();
        assertThat(queue.leave()).isTrue();
        assertThat(queue.assigned(TICKET.getTicketId())).isTrue();
        queue.left(false);
        queue.sync(stale, TICKET);
        assertThat(queue.phase()).isEqualTo(IDLE);
    }

    @Test
    void timedOutPartyAssignmentRestoresTheOriginalTicketAndCanBeCancelled() {
        var queue = new QueueState();
        queue.sync(queue.revision(), TICKET);
        long beforeAssignment = queue.revision();
        queue.assigned(TICKET.getTicketId());
        queue.sync(beforeAssignment, TICKET);
        assertThat(queue.phase()).isEqualTo(IDLE);
        queue.sync(queue.revision(), TICKET);
        assertThat(queue.ticket()).isEqualTo(TICKET);
        assertThat(queue.leave()).isTrue();
    }

    @Test
    void recognizesPartyTicketFromPollingAndUpdatesItsPosition() {
        var queue = new QueueState();
        queue.sync(queue.revision(), TICKET);
        queue.sync(queue.revision(), TICKET.toBuilder().setPosition(1).build());
        assertThat(queue.ticket().getPosition()).isEqualTo(1);
        queue.sync(queue.revision(), GetTicketResponse.getDefaultInstance());
        assertThat(queue.phase()).isEqualTo(IDLE);
    }
}
