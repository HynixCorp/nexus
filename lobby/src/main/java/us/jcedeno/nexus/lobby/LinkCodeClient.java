package us.jcedeno.nexus.lobby;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeRequest;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeResponse;
import us.jcedeno.nexus.proto.v1.PlayerRef;

/** Minimal AuthService client for actions performed by the trusted lobby. */
final class LinkCodeClient implements AutoCloseable {
    record Code(String value, Instant expiresAt) {
        static Code from(CreateLinkCodeResponse response) {
            if (!response.getCode().matches("[2-9A-HJ-NP-Z]{6}") || !response.hasExpiresAt()) {
                throw new IllegalArgumentException("Invalid link code response");
            }
            var expiry = response.getExpiresAt();
            return new Code(response.getCode(), Instant.ofEpochSecond(expiry.getSeconds(), expiry.getNanos()));
        }
    }

    private final ConnectTransport transport;

    LinkCodeClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(5));
    }

    static LinkCodeClient fromEnvironment(Map<String, String> environment) {
        String token = environment.getOrDefault("NEXUS_TOKEN", "");
        if (token.isBlank()) return null;
        String endpoint = environment.getOrDefault("NEXUS_CONTROLPLANE_URL", "");
        return new LinkCodeClient(URI.create(endpoint.isBlank() ? "http://127.0.0.1:8080" : endpoint), token);
    }

    CompletableFuture<Code> create(PlayerRef player) {
        return transport.call("AuthService", "CreateLinkCode", CreateLinkCodeRequest.newBuilder().setPlayer(player).build(),
            CreateLinkCodeResponse.parser(), false).thenApply(Code::from);
    }

    @Override
    public void close() {
        transport.close();
    }
}
