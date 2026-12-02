package us.jcedeno.nexus.client.growth;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.ClaimDailyRewardRequest;
import us.jcedeno.nexus.proto.v1.ClaimDailyRewardResponse;
import us.jcedeno.nexus.proto.v1.DailyReward;
import us.jcedeno.nexus.proto.v1.GetDailyRewardRequest;
import us.jcedeno.nexus.proto.v1.GetDailyRewardResponse;
import us.jcedeno.nexus.proto.v1.GetReferralCodeRequest;
import us.jcedeno.nexus.proto.v1.GetReferralCodeResponse;
import us.jcedeno.nexus.proto.v1.GetVoteStatusRequest;
import us.jcedeno.nexus.proto.v1.GetVoteStatusResponse;
import us.jcedeno.nexus.proto.v1.RedeemReferralCodeRequest;
import us.jcedeno.nexus.proto.v1.RedeemReferralCodeResponse;

/** Asynchronous player growth operations for a trusted lobby or proxy. */
public final class GrowthClient implements AutoCloseable {
    private static final String SERVICE = "GrowthService";
    private final ConnectTransport transport;

    /** Creates a client for a service endpoint or the pod agent's loopback relay. */
    public GrowthClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(5));
    }

    /** Returns a client if the workload has a token or a relay, or null if neither is available. */
    public static GrowthClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return access.authorized() ? new GrowthClient(access.url(), access.token()) : null;
    }

    /** Reads the current UTC date, streak, claim state and fixed reward calendar. */
    public CompletableFuture<DailyReward> getDailyReward(UUID player) {
        return transport.call(SERVICE, "GetDailyReward",
            GetDailyRewardRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetDailyRewardResponse.parser(), true).thenApply(GetDailyRewardResponse::getReward);
    }

    /** Claims the reward for the date returned by getDailyReward, preserving that date on retries. */
    public CompletableFuture<DailyReward> claimDailyReward(UUID player, LocalDate utcDay) {
        return transport.call(SERVICE, "ClaimDailyReward", ClaimDailyRewardRequest.newBuilder()
            .setPlayerUuid(player.toString()).setDay(utcDay.toString()).build(),
            ClaimDailyRewardResponse.parser(), true).thenApply(ClaimDailyRewardResponse::getReward);
    }

    /** Reads vote links, cooldowns, streak and the current vote party's progress. */
    public CompletableFuture<GetVoteStatusResponse> getVoteStatus(UUID player) {
        return transport.call(SERVICE, "GetVoteStatus",
            GetVoteStatusRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetVoteStatusResponse.parser(), true);
    }

    /** Gets or initializes the player's permanent invite code. */
    public CompletableFuture<GetReferralCodeResponse> getReferralCode(UUID player) {
        return transport.call(SERVICE, "GetReferralCode",
            GetReferralCodeRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetReferralCodeResponse.parser(), true);
    }

    /** Applies a friend's code subject to referral eligibility. */
    public CompletableFuture<GetReferralCodeResponse> redeemReferralCode(UUID player, String code) {
        return transport.call(SERVICE, "RedeemReferralCode", RedeemReferralCodeRequest.newBuilder()
            .setPlayerUuid(player.toString()).setCode(code).build(),
            RedeemReferralCodeResponse.parser(), true).thenApply(RedeemReferralCodeResponse::getReferral);
    }

    @Override
    public void close() {
        transport.close();
    }
}
