package us.jcedeno.nexus.client.social;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.*;

/** Async Connect client for lobby and proxy social features. */
public interface SocialClient extends AutoCloseable {
    /** NATS subject for SocialEvent messages. */
    String EVENT_SUBJECT = "nexus.social.event";

    /** Creates a client for a service token or a workload relay. */
    static SocialClient connect(URI endpoint, String token) {
        return new HttpSocialClient(new ConnectTransport(endpoint, token, Duration.ofSeconds(5)));
    }

    /** Reads workload access from the environment. Returns null without authorized access. */
    static SocialClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return access.authorized() ? connect(access.url(), access.token()) : null;
    }

    /** Read friends, requests, blocks and privacy settings. */
    CompletableFuture<GetFriendsResponse> getFriends(GetFriendsRequest request);

    /** Request, accept, remove, block or join a friend. */
    CompletableFuture<ChangeFriendResponse> changeFriend(ChangeFriendRequest request);

    /** Update the supplied privacy settings. */
    CompletableFuture<UpdateSocialSettingsResponse> updateSettings(UpdateSocialSettingsRequest request);

    /** Send a private message or reply to the most recent correspondent. */
    CompletableFuture<SendSocialMessageResponse> sendMessage(SendSocialMessageRequest request);

    /** Read the current party and outstanding invitations. */
    CompletableFuture<GetSocialPartyResponse> getParty(GetSocialPartyRequest request);

    /** Update a party, send group chat or warp its members. */
    CompletableFuture<ChangeSocialPartyResponse> changeParty(ChangeSocialPartyRequest request);

    /** Queue the current party roster with its leader first. */
    CompletableFuture<EnqueueSocialPartyResponse> enqueueParty(EnqueueSocialPartyRequest request);

    /** Read guild membership, invitations and any reviewable requests. */
    CompletableFuture<GetSocialGuildResponse> getGuild(GetSocialGuildRequest request);

    /** Create a guild, manage its members or send guild chat. */
    CompletableFuture<ChangeSocialGuildResponse> changeGuild(ChangeSocialGuildRequest request);

    /** Read the guild XP leaderboard. */
    CompletableFuture<GetGuildLeaderboardResponse> getGuildLeaderboard(GetGuildLeaderboardRequest request);

    /** Read display tags for a set of player UUIDs. */
    CompletableFuture<GetGuildTagsResponse> getGuildTags(GetGuildTagsRequest request);

    @Override
    void close();
}

record HttpSocialClient(ConnectTransport transport) implements SocialClient {
    @Override
    public CompletableFuture<GetFriendsResponse> getFriends(GetFriendsRequest request) {
        return transport.call("SocialService", "GetFriends", request, GetFriendsResponse.parser(), true);
    }

    @Override
    public CompletableFuture<ChangeFriendResponse> changeFriend(ChangeFriendRequest request) {
        return transport.call("SocialService", "ChangeFriend", request, ChangeFriendResponse.parser(), false);
    }

    @Override
    public CompletableFuture<UpdateSocialSettingsResponse> updateSettings(UpdateSocialSettingsRequest request) {
        return transport.call("SocialService", "UpdateSocialSettings", request, UpdateSocialSettingsResponse.parser(), false);
    }

    @Override
    public CompletableFuture<SendSocialMessageResponse> sendMessage(SendSocialMessageRequest request) {
        return transport.call("SocialService", "SendSocialMessage", request, SendSocialMessageResponse.parser(), false);
    }

    @Override
    public CompletableFuture<GetSocialPartyResponse> getParty(GetSocialPartyRequest request) {
        return transport.call("SocialService", "GetSocialParty", request, GetSocialPartyResponse.parser(), true);
    }

    @Override
    public CompletableFuture<ChangeSocialPartyResponse> changeParty(ChangeSocialPartyRequest request) {
        return transport.call("SocialService", "ChangeSocialParty", request, ChangeSocialPartyResponse.parser(), false);
    }

    @Override
    public CompletableFuture<EnqueueSocialPartyResponse> enqueueParty(EnqueueSocialPartyRequest request) {
        return transport.call("SocialService", "EnqueueSocialParty", request, EnqueueSocialPartyResponse.parser(), false);
    }

    @Override
    public CompletableFuture<GetSocialGuildResponse> getGuild(GetSocialGuildRequest request) {
        return transport.call("SocialService", "GetSocialGuild", request, GetSocialGuildResponse.parser(), true);
    }

    @Override
    public CompletableFuture<ChangeSocialGuildResponse> changeGuild(ChangeSocialGuildRequest request) {
        return transport.call("SocialService", "ChangeSocialGuild", request, ChangeSocialGuildResponse.parser(), false);
    }

    @Override
    public CompletableFuture<GetGuildLeaderboardResponse> getGuildLeaderboard(GetGuildLeaderboardRequest request) {
        return transport.call("SocialService", "GetGuildLeaderboard", request, GetGuildLeaderboardResponse.parser(), true);
    }

    @Override
    public CompletableFuture<GetGuildTagsResponse> getGuildTags(GetGuildTagsRequest request) {
        return transport.call("SocialService", "GetGuildTags", request, GetGuildTagsResponse.parser(), true);
    }

    @Override
    public void close() {
        transport.close();
    }
}
