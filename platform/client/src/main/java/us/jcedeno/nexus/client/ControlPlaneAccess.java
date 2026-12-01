package us.jcedeno.nexus.client;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * How a process reaches the control plane: the endpoint, the bearer token it sends, and whether the endpoint
 * is the pod agent's loopback relay.
 *
 * <p>When a managed pod's token is delivered as a renewable file, the agent relays control-plane requests on
 * its loopback listener and signs each one with the pod's current token. It then points
 * {@code NEXUS_CONTROLPLANE_URL} at that listener and removes {@code NEXUS_TOKEN} from Paper's environment.
 * A blank token is therefore valid for the relay, and the client omits the {@code Authorization} header.
 *
 * @param url control-plane base URL
 * @param token bearer token, blank when the relay signs requests or none is configured
 * @param relayed whether {@code url} is the agent's loopback relay
 */
public record ControlPlaneAccess(URI url, String token, boolean relayed) {
    /** Control-plane URL used when {@code NEXUS_CONTROLPLANE_URL} is unset. */
    public static final String DEFAULT_URL = "http://127.0.0.1:8080";

    /** Normalizes a missing token to blank. */
    public ControlPlaneAccess {
        Objects.requireNonNull(url, "url");
        token = token == null ? "" : token.strip();
    }

    /**
     * Reads {@code NEXUS_CONTROLPLANE_URL}, {@code NEXUS_TOKEN} and {@code NEXUS_AGENT_URL}. A token is never
     * sent to the relay, which replaces the header anyway.
     *
     * @throws IllegalArgumentException when the control-plane URL is malformed
     */
    public static ControlPlaneAccess fromEnvironment(Map<String, String> environment) {
        String configured = environment.get("NEXUS_CONTROLPLANE_URL");
        URI url = URI.create(configured == null || configured.isBlank() ? DEFAULT_URL : configured.strip());
        return of(url, environment.get("NEXUS_TOKEN"), environment);
    }

    /**
     * Access for an endpoint and token obtained elsewhere, such as the agent's identity. The agent URL comes
     * from {@code NEXUS_AGENT_URL} and defaults to the loopback listener.
     */
    public static ControlPlaneAccess of(URI url, String token, Map<String, String> environment) {
        boolean relayed = isAgentRelay(url, URI.create(NexusClients.agentUrl(environment)));
        return new ControlPlaneAccess(url, relayed ? "" : token, relayed);
    }

    /**
     * Whether {@code controlPlane} names the agent's own listener on a loopback address, which relays and signs
     * control-plane requests for Paper.
     */
    public static boolean isAgentRelay(URI controlPlane, URI agent) {
        if (!loopback(controlPlane.getHost()) || !loopback(agent.getHost())) return false;
        return port(controlPlane) == port(agent) && Objects.equals(controlPlane.getScheme(), agent.getScheme());
    }

    /** Whether calls carry an identity: a bearer token, or the relay that adds the pod's token. */
    public boolean authorized() {
        return relayed || !token.isBlank();
    }

    private static boolean loopback(String host) {
        if (host == null) return false;
        String name = host.toLowerCase(Locale.ROOT);
        return name.equals("localhost") || name.equals("[::1]") || name.equals("::1") || name.matches("127(\\.\\d{1,3}){3}");
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
