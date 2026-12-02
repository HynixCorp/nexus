package us.jcedeno.nexus.client;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.*;

/** Connect implementation of the asynchronous control-plane facade. */
public final class HttpControlPlaneClient implements ControlPlaneClient {
    private final ConnectTransport transport;

    /** Creates a client with a four-second total deadline per RPC. */
    public HttpControlPlaneClient(URI baseUrl, String token) {
        this(baseUrl, token, Duration.ofSeconds(4));
    }

    /** Creates a client with a caller-supplied deadline. */
    public HttpControlPlaneClient(URI baseUrl, String token, Duration timeout) {
        this(baseUrl, token, timeout, ConnectTransport.DEFAULT_MAX_RESPONSE_BYTES);
    }

    /** Creates a client with a caller-supplied deadline and response byte limit. */
    public HttpControlPlaneClient(URI baseUrl, String token, Duration timeout, int maxResponseBytes) {
        transport = new ConnectTransport(baseUrl, token, timeout, maxResponseBytes);
    }

    @Override
    public CompletableFuture<Server> createServer(CreateServerRequest request) {
        return transport.call("ServerService", "CreateServer", request,
            CreateServerResponse.parser(), false).thenApply(CreateServerResponse::getServer);
    }

    @Override
    public CompletableFuture<Server> getServer(String id) {
        return transport.call("ServerService", "GetServer", GetServerRequest.newBuilder().setId(id).build(),
            GetServerResponse.parser(), true).thenApply(GetServerResponse::getServer);
    }

    @Override
    public CompletableFuture<ListServersResponse> listServers(ListServersRequest request) {
        return transport.call("ServerService", "ListServers", request,
            ListServersResponse.parser(), true);
    }

    @Override
    public CompletableFuture<Server> updateServer(UpdateServerRequest request) {
        return transport.call("ServerService", "UpdateServer", request,
            UpdateServerResponse.parser(), false).thenApply(UpdateServerResponse::getServer);
    }

    @Override
    public CompletableFuture<Server> startServer(StartServerRequest request) {
        return transport.call("ServerService", "StartServer", request,
            StartServerResponse.parser(), false).thenApply(StartServerResponse::getServer);
    }

    @Override
    public CompletableFuture<Server> stopServer(StopServerRequest request) {
        return transport.call("ServerService", "StopServer", request,
            StopServerResponse.parser(), false).thenApply(StopServerResponse::getServer);
    }

    @Override
    public CompletableFuture<Void> deleteServer(DeleteServerRequest request) {
        return transport.call("ServerService", "DeleteServer", request,
            DeleteServerResponse.parser(), false).thenApply(ignored -> null);
    }

    @Override
    public CompletableFuture<ResolveHostResponse> resolveHost(ResolveHostRequest request) {
        return transport.call("ServerService", "ResolveHost", request,
            ResolveHostResponse.parser(), !(request.getIsLogin() || request.getIsPing()));
    }

    @Override
    public CompletableFuture<AddCustomDomainResponse> addCustomDomain(AddCustomDomainRequest request) {
        return transport.call("ServerService", "AddCustomDomain", request,
            AddCustomDomainResponse.parser(), false);
    }

    @Override
    public CompletableFuture<ListTemplatesResponse> listTemplates(ListTemplatesRequest request) {
        return transport.call("TemplateService", "ListTemplates", request,
            ListTemplatesResponse.parser(), true);
    }

    @Override
    public CompletableFuture<EnqueueResponse> enqueue(EnqueueRequest request) {
        return transport.call("MatchmakingService", "Enqueue", request,
            EnqueueResponse.parser(), false);
    }

    @Override
    public CompletableFuture<Void> dequeue(String playerUuid) {
        return transport.call("MatchmakingService", "Dequeue", DequeueRequest.newBuilder().setPlayerUuid(playerUuid).build(),
            DequeueResponse.parser(), false).thenApply(ignored -> null);
    }

    @Override
    public CompletableFuture<GetQueuesResponse> getQueues() {
        return transport.call("MatchmakingService", "GetQueues", GetQueuesRequest.getDefaultInstance(),
            GetQueuesResponse.parser(), true);
    }

    @Override
    public CompletableFuture<GetTicketResponse> getTicket(String playerUuid) {
        return transport.call("MatchmakingService", "GetTicket", GetTicketRequest.newBuilder().setPlayerUuid(playerUuid).build(),
            GetTicketResponse.parser(), true);
    }

    @Override
    public CompletableFuture<PlayerProfile> getProfile(String uuid) {
        return transport.call("PlayerService", "GetProfile", GetProfileRequest.newBuilder().setUuid(uuid).build(),
            GetProfileResponse.parser(), true).thenApply(GetProfileResponse::getProfile);
    }

    @Override
    public CompletableFuture<PlayerProfile> touchProfile(TouchProfileRequest request) {
        return transport.call("PlayerService", "TouchProfile", request,
            TouchProfileResponse.parser(), false).thenApply(TouchProfileResponse::getProfile);
    }

    @Override
    public CompletableFuture<PlayerStats> getStats(String uuid, String gameType) {
        return transport.call("PlayerService", "GetStats", GetStatsRequest.newBuilder().setUuid(uuid).setGameType(gameType).build(),
            GetStatsResponse.parser(), true).thenApply(GetStatsResponse::getStats);
    }

    @Override
    public CompletableFuture<LeaderboardResponse> leaderboard(LeaderboardRequest request) {
        return transport.call("PlayerService", "Leaderboard", request,
            LeaderboardResponse.parser(), true);
    }

    @Override
    public CompletableFuture<Party> getParty(String playerUuid) {
        return transport.call("PlayerService", "GetParty", GetPartyRequest.newBuilder().setPlayerUuid(playerUuid).build(),
            GetPartyResponse.parser(), true).thenApply(GetPartyResponse::getParty);
    }

    @Override
    public CompletableFuture<Party> inviteToParty(InviteToPartyRequest request) {
        return transport.call("PlayerService", "InviteToParty", request,
            InviteToPartyResponse.parser(), false).thenApply(InviteToPartyResponse::getParty);
    }

    @Override
    public CompletableFuture<Party> acceptPartyInvite(AcceptPartyInviteRequest request) {
        return transport.call("PlayerService", "AcceptPartyInvite", request,
            AcceptPartyInviteResponse.parser(), false).thenApply(AcceptPartyInviteResponse::getParty);
    }

    @Override
    public CompletableFuture<Void> leaveParty(String playerUuid) {
        return transport.call("PlayerService", "LeaveParty", LeavePartyRequest.newBuilder().setPlayerUuid(playerUuid).build(),
            LeavePartyResponse.parser(), false).thenApply(ignored -> null);
    }

    @Override
    public CompletableFuture<GetPlayerRolesResponse> getPlayerRoles(java.util.Collection<String> uuids) {
        return transport.call("PlayerService", "GetPlayerRoles", GetPlayerRolesRequest.newBuilder().addAllUuids(uuids).build(),
            GetPlayerRolesResponse.parser(), true);
    }

    @Override
    public void close() {
        transport.close();
    }
}
