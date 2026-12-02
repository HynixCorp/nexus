package us.jcedeno.nexus.client.progression;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.BattlePassProgress;
import us.jcedeno.nexus.proto.v1.BattlePassTier;
import us.jcedeno.nexus.proto.v1.BattlePassTrack;
import us.jcedeno.nexus.proto.v1.ClaimBattlePassRewardRequest;
import us.jcedeno.nexus.proto.v1.ClaimBattlePassRewardResponse;
import us.jcedeno.nexus.proto.v1.ClaimQuestRequest;
import us.jcedeno.nexus.proto.v1.ClaimQuestResponse;
import us.jcedeno.nexus.proto.v1.GetBattlePassRequest;
import us.jcedeno.nexus.proto.v1.GetBattlePassResponse;
import us.jcedeno.nexus.proto.v1.GetProgressionLeaderboardRequest;
import us.jcedeno.nexus.proto.v1.GetProgressionLeaderboardResponse;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileRequest;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileResponse;
import us.jcedeno.nexus.proto.v1.GetQuestsRequest;
import us.jcedeno.nexus.proto.v1.GetQuestsResponse;
import us.jcedeno.nexus.proto.v1.ProgressionProfile;
import us.jcedeno.nexus.proto.v1.ProgressionQuest;
import us.jcedeno.nexus.proto.v1.RerollQuestRequest;
import us.jcedeno.nexus.proto.v1.RerollQuestResponse;
import us.jcedeno.nexus.proto.v1.SetProgressionPrivacyRequest;
import us.jcedeno.nexus.proto.v1.SetProgressionPrivacyResponse;

/** Asynchronous Connect client for profiles, leaderboards and player rewards. */
public final class ProgressionClient implements AutoCloseable {
    /** Level-up notifications encoded as ProgressionEvent. */
    public static final String LEVEL_SUBJECT = "nexus.progression.level";
    /** Quest completion notifications encoded as ProgressionEvent. */
    public static final String QUEST_SUBJECT = "nexus.progression.quest";
    /** Achievement unlock notifications encoded as ProgressionEvent. */
    public static final String ACHIEVEMENT_SUBJECT = "nexus.progression.achievement";
    /** Battle-pass tier notifications encoded as ProgressionEvent. */
    public static final String PASS_SUBJECT = "nexus.progression.pass";

    private final ConnectTransport transport;

    /** Creates a client for the control plane or a Paper workload's agent relay. */
    public ProgressionClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(8));
    }

    /** Creates a client using the configured endpoint and service credential. */
    public static ProgressionClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return new ProgressionClient(access.url(), access.token());
    }

    /** Gets the player's public profile without requesting owner access. */
    public CompletableFuture<ProgressionProfile> getProfile(UUID player) {
        return getProfile(player, null);
    }

    /** Gets a profile as a connected viewer. Owners may read their own private profile. */
    public CompletableFuture<ProgressionProfile> getProfile(UUID player, UUID viewer) {
        var request = GetProgressionProfileRequest.newBuilder().setPlayerUuid(player.toString());
        if (viewer != null) request.setActorUuid(viewer.toString());
        return call("GetProgressionProfile", request.build(), GetProgressionProfileResponse.parser())
            .thenApply(GetProgressionProfileResponse::getProfile);
    }

    /** Changes the visibility of the connected player's own progression profile. */
    public CompletableFuture<Void> setPrivacy(UUID player, boolean privateProfile) {
        var request = SetProgressionPrivacyRequest.newBuilder().setActorUuid(player.toString())
            .setPrivate(privateProfile).build();
        return call("SetProgressionPrivacy", request, SetProgressionPrivacyResponse.parser()).thenApply(ignored -> null);
    }

    /** Fetches the requested leaderboard and, with an actor, the player's position. */
    public CompletableFuture<GetProgressionLeaderboardResponse> getLeaderboard(GetProgressionLeaderboardRequest request) {
        return call("GetProgressionLeaderboard", request, GetProgressionLeaderboardResponse.parser());
    }

    /** Lists active assignments. An empty game includes all configured pools. */
    public CompletableFuture<List<ProgressionQuest>> getQuests(UUID player, String game) {
        var request = GetQuestsRequest.newBuilder().setActorUuid(player.toString()).setGameType(game).build();
        return call("GetQuests", request, GetQuestsResponse.parser()).thenApply(GetQuestsResponse::getQuestsList);
    }

    /** Rerolls an incomplete quest once for free and returns the replacement assignment. */
    public CompletableFuture<ProgressionQuest> rerollQuest(UUID player, String questId) {
        var request = RerollQuestRequest.newBuilder().setActorUuid(player.toString()).setQuestId(questId).build();
        return call("RerollQuest", request, RerollQuestResponse.parser()).thenApply(RerollQuestResponse::getQuest);
    }

    /** Claims a completed quest using its stable assignment ID. */
    public CompletableFuture<ProgressionQuest> claimQuest(UUID player, String questId) {
        var request = ClaimQuestRequest.newBuilder().setActorUuid(player.toString()).setQuestId(questId).build();
        return call("ClaimQuest", request, ClaimQuestResponse.parser()).thenApply(ClaimQuestResponse::getQuest);
    }

    /** Gets pass progress and rewards. An empty season ID selects the active season. */
    public CompletableFuture<BattlePassProgress> getBattlePass(UUID player, String seasonId) {
        var request = GetBattlePassRequest.newBuilder().setActorUuid(player.toString()).setSeasonId(seasonId).build();
        return call("GetBattlePass", request, GetBattlePassResponse.parser()).thenApply(GetBattlePassResponse::getProgress);
    }

    /** Claims a fixed reward for a reached tier on an unlocked track. */
    public CompletableFuture<BattlePassTier> claimBattlePassReward(UUID player, String seasonId, int tier,
                                                                   BattlePassTrack track) {
        var request = ClaimBattlePassRewardRequest.newBuilder().setActorUuid(player.toString())
            .setSeasonId(seasonId).setTier(tier).setTrack(track).build();
        return call("ClaimBattlePassReward", request, ClaimBattlePassRewardResponse.parser())
            .thenApply(ClaimBattlePassRewardResponse::getTier);
    }

    private <R extends MessageLite> CompletableFuture<R> call(String method, MessageLite request, Parser<R> parser) {
        return transport.call("ProgressionService", method, request, parser, true);
    }

    @Override
    public void close() {
        transport.close();
    }
}
