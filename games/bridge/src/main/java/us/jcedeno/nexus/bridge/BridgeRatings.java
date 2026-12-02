package us.jcedeno.nexus.bridge;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.proto.v1.ProgressionProfile;
import us.jcedeno.nexus.proto.v1.ProgressionRank;

final class BridgeRatings implements AutoCloseable {
    private final String mode;
    private final ProgressionClient progression;
    private final Map<UUID, ProgressionRank> ratings = new ConcurrentHashMap<>();

    BridgeRatings(String mode, ProgressionClient progression) {
        this.mode = mode;
        this.progression = progression;
    }

    CompletableFuture<Void> load(UUID player) {
        return progression.getProfile(player, player).exceptionallyCompose(failure -> retryProfile(player, failure))
            .thenAccept(profile -> profile.getRanksList().stream()
                .filter(rank -> rank.getGameType().equals("bridge") && rank.getMode().equals(mode)
                    && rank.getSeasonId().equals(profile.getSeasonId()))
                .findFirst().ifPresent(rank -> ratings.put(player, rank)));
    }

    private CompletableFuture<ProgressionProfile> retryProfile(UUID player, Throwable failure) {
        Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
        if (!(cause instanceof NexusRpcException error) || !error.code().equals("not_found")) {
            return CompletableFuture.failedFuture(failure);
        }
        // Paper's join event can precede the proxy's location write that authorizes private profile reads.
        return CompletableFuture.completedFuture(player).thenComposeAsync(id -> progression.getProfile(id, id),
            CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS));
    }

    ProgressionRank rating(UUID player) {
        return ratings.get(player);
    }

    @Override public void close() {
        progression.close();
    }
}
