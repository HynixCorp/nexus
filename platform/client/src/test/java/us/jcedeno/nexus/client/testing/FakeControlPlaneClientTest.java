package us.jcedeno.nexus.client.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_READY;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_STARTING;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.EnqueueRequest;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ResolveHostRequest;
import us.jcedeno.nexus.proto.v1.ServerLifecycleEvent;
import us.jcedeno.nexus.proto.v1.StopServerRequest;

class FakeControlPlaneClientTest {
    @Test
    @SuppressWarnings("try")
    void wakesASeededServerAndUpdatesThePairedEventBus() throws Exception {
        try (var events = new FakeNexusEvents(); var client = new FakeControlPlaneClient(events)) {
            String serverId = "mossy-hollow";
            var ready = new CompletableFuture<ServerLifecycleEvent>();
            try (var subscription = events.subscribe(NexusEvents.SUBJECT_SERVER_LIFECYCLE,
                ServerLifecycleEvent.parser(), event -> {
                    if (event.getServer().getId().equals(serverId) && event.getServer().getPhase() == SERVER_PHASE_READY) {
                        ready.complete(event);
                    }
                })) {
                var response = client.resolveHost(ResolveHostRequest.newBuilder()
                    .setHostname(serverId + DevFixtures.PLAY_DOMAIN).setIsPing(true).build()).join();
                assertThat(response.getWaking()).isTrue();
                assertThat(response.getServer().getPhase()).isEqualTo(SERVER_PHASE_STARTING);
                assertThat(ready.get(4, TimeUnit.SECONDS).getServer().hasAddress()).isTrue();
                assertThat(events.serverStatus(serverId)).isPresent();

                client.stopServer(StopServerRequest.newBuilder().setId(serverId).build()).join();
                assertThat(events.serverStatus(serverId)).isEmpty();
            }
        }
    }

    @Test
    void keepsPartyQueueTicketsConsistentAcrossMemberOperations() {
        try (var client = new FakeControlPlaneClient()) {
            var queued = client.enqueue(EnqueueRequest.newBuilder().setGameType("uhc").setMode("duos")
                .addPlayers(PlayerRef.newBuilder().setUuid("leader"))
                .addPlayers(PlayerRef.newBuilder().setUuid("partner")).build()).join();

            assertThat(client.getTicket("partner").join().getTicketId()).isEqualTo(queued.getTicketId());
            assertThat(client.getQueues().join().getQueuesList()).anySatisfy(queue -> {
                assertThat(queue.getGameType()).isEqualTo("uhc");
                assertThat(queue.getPlayersQueued()).isEqualTo(7);
            });

            client.dequeue("partner").join();
            assertThat(client.getTicket("leader").join().getTicketId()).isEmpty();
        }
    }
}
