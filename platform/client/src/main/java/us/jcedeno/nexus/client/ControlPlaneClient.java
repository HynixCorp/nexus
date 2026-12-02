package us.jcedeno.nexus.client;

import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.*;

/**
 * Async facade over the control-plane Connect API (see /proto/nexus/v1). Implementations must be
 * thread-safe, apply per-call timeouts, retry idempotent reads with backoff, and attach
 * {@code Authorization: Bearer <token>}.
 */
public interface ControlPlaneClient extends AutoCloseable {
    // ServerService
    CompletableFuture<Server> createServer(CreateServerRequest request);
    CompletableFuture<Server> getServer(String id);
    CompletableFuture<ListServersResponse> listServers(ListServersRequest request);
    CompletableFuture<Server> updateServer(UpdateServerRequest request);
    CompletableFuture<Server> startServer(StartServerRequest request);
    CompletableFuture<Server> stopServer(StopServerRequest request);
    CompletableFuture<Void> deleteServer(DeleteServerRequest request);
    CompletableFuture<ResolveHostResponse> resolveHost(ResolveHostRequest request);
    CompletableFuture<AddCustomDomainResponse> addCustomDomain(AddCustomDomainRequest request);

    // TemplateService
    CompletableFuture<ListTemplatesResponse> listTemplates(ListTemplatesRequest request);

    // MatchmakingService
    CompletableFuture<EnqueueResponse> enqueue(EnqueueRequest request);
    CompletableFuture<Void> dequeue(String playerUuid);
    CompletableFuture<GetQueuesResponse> getQueues();
    CompletableFuture<GetTicketResponse> getTicket(String playerUuid);

    // PlayerService
    CompletableFuture<PlayerProfile> getProfile(String uuid);
    CompletableFuture<PlayerProfile> touchProfile(TouchProfileRequest request);
    CompletableFuture<PlayerStats> getStats(String uuid, String gameType);
    CompletableFuture<LeaderboardResponse> leaderboard(LeaderboardRequest request);
    CompletableFuture<Party> getParty(String playerUuid);
    CompletableFuture<Party> inviteToParty(InviteToPartyRequest request);
    CompletableFuture<Party> acceptPartyInvite(AcceptPartyInviteRequest request);
    CompletableFuture<Void> leaveParty(String playerUuid);

    /**
     * Reads the network roles of up to 200 players. The response has one entry per distinct UUID, in request
     * order, with an empty role list for a player without roles or a profile.
     */
    CompletableFuture<GetPlayerRolesResponse> getPlayerRoles(java.util.Collection<String> uuids);

    @Override
    void close();
}
