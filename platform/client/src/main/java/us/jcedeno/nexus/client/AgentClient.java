package us.jcedeno.nexus.client;

import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.*;

/** Client for AgentLocalService (nexus-agent on 127.0.0.1:9100 by default, env NEXUS_AGENT_URL). */
public interface AgentClient extends AutoCloseable {
    CompletableFuture<ServerIdentity> identify();
    CompletableFuture<HeartbeatResponse> heartbeat(InstanceHeartbeat heartbeat);
    CompletableFuture<Void> reportMatchResult(MatchResult result);
    CompletableFuture<Void> requestShutdown(String reason, int delaySeconds);

    @Override
    void close();
}
