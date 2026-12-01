package us.jcedeno.nexus.client;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeRequest;
import us.jcedeno.nexus.proto.v1.CreateLinkCodeResponse;
import us.jcedeno.nexus.proto.v1.PlayerRef;

/**
 * Minimal {@code AuthService} client for actions a trusted issuer performs for a connected player, such as the
 * lobby's {@code /link} command. The control plane accepts {@code CreateLinkCode} only from a {@code lobby}
 * credential, directly or through the pod agent's relay.
 */
public final class LinkCodeClient implements AutoCloseable {
    /**
     * A dashboard link code.
     *
     * @param value six characters from the unambiguous alphabet {@code 2-9 A-H J-N P-Z}
     * @param expiresAt when the control plane stops accepting the code
     */
    public record Code(String value, Instant expiresAt) {
        /**
         * Validates a {@code CreateLinkCode} response.
         *
         * @throws IllegalArgumentException when the code is malformed or has no expiry
         */
        static Code from(CreateLinkCodeResponse response) {
            if (!response.getCode().matches("[2-9A-HJ-NP-Z]{6}") || !response.hasExpiresAt()) {
                throw new IllegalArgumentException("Invalid link code response");
            }
            var expiry = response.getExpiresAt();
            return new Code(response.getCode(), Instant.ofEpochSecond(expiry.getSeconds(), expiry.getNanos()));
        }
    }

    private final ConnectTransport transport;

    /**
     * A client for an endpoint and bearer token.
     *
     * @param endpoint control-plane base URL
     * @param token bearer token, blank to send none (the agent relay signs requests itself)
     */
    public LinkCodeClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(5));
    }

    /**
     * A client for the lobby's control-plane identity, or {@code null} when it has none: neither a bearer token
     * nor the pod agent's loopback relay, which signs requests with the lobby's current token.
     *
     * @param environment process environment ({@code NEXUS_CONTROLPLANE_URL}, {@code NEXUS_TOKEN}, {@code NEXUS_AGENT_URL})
     * @return a client, or {@code null} without a control-plane identity
     */
    public static LinkCodeClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return access.authorized() ? new LinkCodeClient(access.url(), access.token()) : null;
    }

    /**
     * Requests a link code for a player whose connection the caller authenticated.
     *
     * @param player the connected player
     * @return the code, or a failure with {@link NexusRpcException} for a refused call
     */
    public CompletableFuture<Code> create(PlayerRef player) {
        return transport.call("AuthService", "CreateLinkCode", CreateLinkCodeRequest.newBuilder().setPlayer(player).build(),
            CreateLinkCodeResponse.parser(), false).thenApply(Code::from);
    }

    @Override
    public void close() {
        transport.close();
    }
}
