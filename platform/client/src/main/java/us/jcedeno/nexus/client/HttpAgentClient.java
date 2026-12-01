package us.jcedeno.nexus.client;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.*;

/** Connect client for the colocated nexus-agent. */
public final class HttpAgentClient implements AgentClient {
    private final ConnectTransport transport;
    private final ConnectTransport identityTransport;

    /** Uses NEXUS_AGENT_URL or the default loopback endpoint. */
    public HttpAgentClient() {
        this(URI.create(NexusClients.agentUrl(System.getenv())));
    }

    /** Uses an explicit agent endpoint with a short independent deadline for identity. */
    public HttpAgentClient(URI baseUrl) {
        transport = new ConnectTransport(baseUrl, null, Duration.ofSeconds(3));
        identityTransport = new ConnectTransport(baseUrl, null, Duration.ofMillis(750));
    }

    @Override
    public CompletableFuture<ServerIdentity> identify() {
        return identityTransport.call("AgentLocalService", "Identify", IdentifyRequest.getDefaultInstance(),
            IdentifyResponse.parser(), true).thenApply(IdentifyResponse::getIdentity);
    }

    @Override
    public CompletableFuture<HeartbeatResponse> heartbeat(InstanceHeartbeat heartbeat) {
        return transport.call("AgentLocalService", "Heartbeat", HeartbeatRequest.newBuilder().setHeartbeat(heartbeat).build(),
            HeartbeatResponse.parser(), false);
    }

    @Override
    public CompletableFuture<Void> reportMatchResult(MatchResult result) {
        return transport.call("AgentLocalService", "ReportMatchResult", ReportMatchResultRequest.newBuilder().setResult(result).build(),
            ReportMatchResultResponse.parser(), false).thenApply(ignored -> null);
    }

    @Override
    public CompletableFuture<Void> requestShutdown(String reason, int delaySeconds) {
        return transport.call("AgentLocalService", "RequestShutdown", RequestShutdownRequest.newBuilder().setReason(reason).setDelaySeconds(delaySeconds).build(),
            RequestShutdownResponse.parser(), false).thenApply(ignored -> null);
    }

    @Override
    public void close() {
        transport.close();
        identityTransport.close();
    }
}
