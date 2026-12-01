package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static us.jcedeno.nexus.client.NexusEvents.SUBJECT_SERVER_LIFECYCLE;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_READY;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_STARTING;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.testing.FakeControlPlaneClient;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.proto.v1.*;

class StandaloneFlowTest {
    @Test
    void stagedCreateAndPublicWakeAnnounceReadyAndPopulateTheLiveIndex() throws Exception {
        String player = UUID.randomUUID().toString();
        try (var events = new FakeNexusEvents(); var rpc = new FakeControlPlaneClient(events)) {
            var createdReady = new CompletableFuture<Server>();
            var awakenedReady = new CompletableFuture<Server>();
            var subscription = events.subscribe(SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.parser(), event -> {
                var server = event.getServer();
                if (server.getPhase() != SERVER_PHASE_READY) return;
                if (server.getSlug().equals("saturday-uhc")) createdReady.complete(server);
                if (server.getId().equals("mossy-hollow")) awakenedReady.complete(server);
            });
            try (subscription) {
                var templates = rpc.listTemplates(ListTemplatesRequest.newBuilder().setPlayerCreatableOnly(true).build()).join();
                var uhc = templates.getTemplatesList().stream().filter(template -> template.getId().equals("uhc-custom"))
                    .findFirst().orElseThrow();
                var options = new TemplateForm(uhc, Map.of("teams.size", "4", "uhc.scenarios", "cutclean,timber"));
                Server pending = rpc.createServer(CreateServerRequest.newBuilder().setTemplateId(uhc.getId())
                    .setDisplayName("Saturday UHC").setActorUuid(player).setVisibility(Visibility.VISIBILITY_PRIVATE)
                    .putAllSettings(options.read(field -> null)).build()).join();
                assertThat(pending.getPhase()).isEqualTo(SERVER_PHASE_STARTING);
                assertThat(pending.getSettingsMap()).containsEntry("teams.size", "4").containsEntry("uhc.scenarios", "cutclean,timber");

                Server sleeping = rpc.getServer("mossy-hollow").join();
                var start = StartServerRequest.newBuilder().setActorUuid(player).setId(sleeping.getId()).build();
                assertThatThrownBy(() -> rpc.startServer(start).join()).hasCauseInstanceOf(NexusRpcException.class);
                var resolved = rpc.resolveHost(ResolveHostRequest.newBuilder().setIsLogin(true).setPlayerUuid(player)
                    .setHostname(sleeping.getHostnames(0)).build()).join();
                assertThat(resolved.getWaking()).isTrue();

                assertThat(createdReady.get(5, TimeUnit.SECONDS).getId()).isEqualTo(pending.getId());
                assertThat(awakenedReady.get(5, TimeUnit.SECONDS).getId()).isEqualTo(sleeping.getId());
                assertThat(events.allServerStatuses().join()).extracting(ServerHeartbeatEvent::getServerId)
                    .contains(pending.getId(), sleeping.getId());
            }
        }
    }
}
