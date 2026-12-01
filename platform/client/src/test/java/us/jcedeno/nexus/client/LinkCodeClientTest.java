package us.jcedeno.nexus.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Timestamp;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeRequest;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeResponse;
import us.jcedeno.nexus.proto.v1.PlayerRef;

class LinkCodeClientTest {
    private record Request(String method, String token, CreateLinkCodeRequest payload) {}

    @Test void requestsACodeForTheConnectedPlayerOverBinaryConnect() throws Exception {
        var player = PlayerRef.newBuilder().setUuid("4eb0052e-59c2-440a-aa2b-b8559ad187eb").setName("Alex").build();
        var expiry = Instant.parse("2026-12-01T20:10:00.250Z");
        byte[] body = CreateLinkCodeResponse.newBuilder().setCode("NEXUS7")
            .setExpiresAt(Timestamp.newBuilder().setSeconds(expiry.getEpochSecond()).setNanos(expiry.getNano()))
            .build().toByteArray();
        var received = new CompletableFuture<Request>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nexus.v1.AuthService/CreateLinkCode", exchange -> {
            try (exchange) {
                var request = CreateLinkCodeRequest.parseFrom(exchange.getRequestBody().readAllBytes());
                received.complete(new Request(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Authorization"), request));
                exchange.getResponseHeaders().set("Content-Type", "application/proto");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var client = new LinkCodeClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "lobby-test-token")) {
            assertThat(client.create(player).get(3, TimeUnit.SECONDS)).isEqualTo(new LinkCodeClient.Code("NEXUS7", expiry));
            assertThat(received.get(3, TimeUnit.SECONDS)).isEqualTo(
                new Request("POST", "Bearer lobby-test-token", CreateLinkCodeRequest.newBuilder().setPlayer(player).build()));
        } finally {
            server.stop(0);
        }
    }

    @Test void needsATokenOrTheAgentRelay() {
        assertThat(LinkCodeClient.fromEnvironment(Map.of())).isNull();
        assertThat(LinkCodeClient.fromEnvironment(Map.of("NEXUS_CONTROLPLANE_URL", "http://nexus-controlplane:8080"))).isNull();
        try (var direct = LinkCodeClient.fromEnvironment(Map.of(
                "NEXUS_CONTROLPLANE_URL", "http://nexus-controlplane:8080", "NEXUS_TOKEN", "lobby-token"));
             var relayed = LinkCodeClient.fromEnvironment(Map.of("NEXUS_CONTROLPLANE_URL", "http://127.0.0.1:9100"))) {
            assertThat(direct).isNotNull();
            assertThat(relayed).isNotNull();
        }
    }

    @Test void sendsNoAuthorizationThroughTheRelay() throws Exception {
        var authorization = new CompletableFuture<String>();
        var expiry = Instant.parse("2026-12-01T20:10:00Z");
        byte[] body = CreateLinkCodeResponse.newBuilder().setCode("NEXUS7")
            .setExpiresAt(Timestamp.newBuilder().setSeconds(expiry.getEpochSecond())).build().toByteArray();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nexus.v1.AuthService/CreateLinkCode", exchange -> {
            try (exchange) {
                authorization.complete(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                exchange.getResponseHeaders().set("Content-Type", "application/proto");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        String relay = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var client = LinkCodeClient.fromEnvironment(Map.of(
                "NEXUS_CONTROLPLANE_URL", relay, "NEXUS_AGENT_URL", relay, "NEXUS_TOKEN", "stale-token"))) {
            assertThat(client).isNotNull();
            client.create(PlayerRef.newBuilder().setUuid("4eb0052e-59c2-440a-aa2b-b8559ad187eb").build()).get(3, TimeUnit.SECONDS);
            assertThat(authorization.get(3, TimeUnit.SECONDS)).isEqualTo("null");
        } finally {
            server.stop(0);
        }
    }
}
