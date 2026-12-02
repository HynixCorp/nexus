package us.jcedeno.nexus.bridge;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileRequest;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileResponse;
import us.jcedeno.nexus.proto.v1.ProgressionRank;

final class BridgeRatings implements AutoCloseable {
    private final String mode;
    private final ConnectTransport transport;
    private final Map<UUID, ProgressionRank> ratings = new ConcurrentHashMap<>();

    BridgeRatings(String mode, ControlPlaneAccess access) {
        this.mode = mode;
        transport = new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(3));
    }

    void load(UUID player) {
        String id = player.toString();
        var request = GetProgressionProfileRequest.newBuilder().setPlayerUuid(id).setActorUuid(id).build();
        transport.call("ProgressionService", "GetProgressionProfile", request, GetProgressionProfileResponse.parser(), true)
            .thenAccept(response -> {
                var profile = response.getProfile();
                profile.getRanksList().stream().filter(rank -> rank.getGameType().equals("bridge")
                    && rank.getMode().equals(mode) && rank.getSeasonId().equals(profile.getSeasonId()))
                    .findFirst().ifPresent(rank -> ratings.put(player, rank));
            });
    }

    ProgressionRank rating(UUID player) {
        return ratings.get(player);
    }

    @Override public void close() {
        transport.close();
    }
}
