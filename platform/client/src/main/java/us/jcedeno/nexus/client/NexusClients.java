package us.jcedeno.nexus.client;

import java.net.URI;
import java.util.Map;

/** Owns the Nexus transport clients configured for a process. */
public record NexusClients(ControlPlaneClient controlPlane, AgentClient agent, NexusEvents events) implements AutoCloseable {
    private static final String DEFAULT_AGENT = "http://127.0.0.1:9100";

    /** Reads URLs and the bearer token from the process environment. See {@link ControlPlaneAccess}. */
    public static NexusClients fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    /**
     * Creates clients from the supplied environment.
     * Absent URLs default to the local control plane, agent and NATS ports.
     */
    public static NexusClients fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        var control = new HttpControlPlaneClient(access.url(), access.token());
        try {
            var agent = new HttpAgentClient(URI.create(agentUrl(environment)));
            try {
                var events = new NatsNexusEvents(value(environment, "NEXUS_NATS_URL", "nats://127.0.0.1:4222"));
                return new NexusClients(control, agent, events);
            } catch (RuntimeException e) {
                agent.close();
                throw e;
            }
        } catch (RuntimeException e) {
            control.close();
            throw e;
        }
    }

    static String agentUrl(Map<String, String> environment) {
        return value(environment, "NEXUS_AGENT_URL", DEFAULT_AGENT);
    }

    private static String value(Map<String, String> environment, String key, String fallback) {
        String value = environment.get(key);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    @Override
    public void close() {
        try (controlPlane; agent; events) {
            // All resources are closed even if one close fails.
        }
    }
}
