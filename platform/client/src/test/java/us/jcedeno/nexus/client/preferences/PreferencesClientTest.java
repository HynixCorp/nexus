package us.jcedeno.nexus.client.preferences;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.DeletePreferenceRequest;
import us.jcedeno.nexus.proto.v1.ListPreferencesRequest;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.proto.v1.PutPreferenceRequest;
import us.jcedeno.nexus.proto.v1.PutPreferenceResponse;

class PreferencesClientTest {
    @Test void transportsScopesAndVersionsAndSurfacesConflicts() throws Exception {
        var document = PreferenceDocument.newBuilder().setSlot(1).setVersion(19).setData(ByteString.copyFromUtf8("123456")).build();
        var calls = new LinkedBlockingQueue<Call>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nexus.v1.PreferencesService/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String method = path.substring(path.lastIndexOf('/') + 1);
                calls.add(new Call(method, exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestBody().readAllBytes()));
                byte[] result = switch (method) {
                    case "ListPreferences" -> ListPreferencesResponse.newBuilder().addDocuments(document).setWritableSlots(4).build().toByteArray();
                    case "PutPreference" -> PutPreferenceResponse.newBuilder().setDocument(document).build().toByteArray();
                    case "DeletePreference" -> "{\"code\":\"aborted\",\"message\":\"preference version changed\"}".getBytes(StandardCharsets.UTF_8);
                    default -> throw new IllegalArgumentException(method);
                };
                boolean deletion = method.equals("DeletePreference");
                exchange.getResponseHeaders().set("Content-Type", deletion ? "application/json" : "application/proto");
                exchange.sendResponseHeaders(deletion ? 409 : 200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var player = PreferencesClient.player(UUID.randomUUID(), "bridge.hotbar");
            try (var client = new PreferencesClient(endpoint, "workload")) {
                assertThat(client.list(player).join().getDocumentsList()).containsExactly(document);
                var list = calls.remove();
                assertThat(list.method()).isEqualTo("ListPreferences");
                assertThat(list.authorization()).isEqualTo("Bearer workload");
                assertThat(ListPreferencesRequest.parseFrom(list.body()).getScope()).isEqualTo(player);

                assertThat(client.put(player, 1, document.getData(), 17).join()).isEqualTo(document);
                var put = PutPreferenceRequest.parseFrom(calls.remove().body());
                assertThat(put.getExpectedVersion()).isEqualTo(17);
                assertThat(put.getSlot()).isEqualTo(1);
                assertThat(put.getData()).isEqualTo(document.getData());

                assertThatThrownBy(() -> client.delete(player, 1, 18).join())
                    .hasCauseInstanceOf(NexusRpcException.class).hasRootCauseMessage("preference version changed");
                assertThat(DeletePreferenceRequest.parseFrom(calls.remove().body()).getExpectedVersion()).isEqualTo(18);
                assertThat(calls).isEmpty();
            }
            try (var relay = PreferencesClient.fromEnvironment(Map.of(
                "NEXUS_CONTROLPLANE_URL", endpoint.toString(), "NEXUS_AGENT_URL", endpoint.toString(), "NEXUS_TOKEN", "ignored"
            ))) {
                relay.list(PreferencesClient.buildBattleHistory()).join();
                var call = calls.remove();
                assertThat(call.authorization()).isNull();
                var scope = ListPreferencesRequest.parseFrom(call.body()).getScope();
                assertThat(scope.getServerGroup()).isTrue();
                assertThat(scope.getPlayerUuid()).isEmpty();
                assertThat(scope.getNamespace()).isEqualTo("buildbattle.recent-themes");
            }
        } finally {
            server.stop(0);
        }
    }

    private record Call(String method, String authorization, byte[] body) {}
}
