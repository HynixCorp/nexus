package us.jcedeno.nexus.duels;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileRequest;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileResponse;
import us.jcedeno.nexus.proto.v1.ProgressionRank;

/** Optional public progression read, including across mixed-version deployments. */
final class DuelRatings implements AutoCloseable {
    private final Duels game;
    private final ConnectTransport transport;
    private final ConcurrentHashMap<UUID, Boolean> reading = new ConcurrentHashMap<>();

    DuelRatings(Duels game, boolean standalone) {
        this.game = game;
        if (standalone) {
            transport = null;
        } else {
            var access = ControlPlaneAccess.fromEnvironment(System.getenv());
            transport = new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(3));
        }
    }

    void show(Player player, boolean requested) {
        UUID id = game.id(player);
        if (transport == null) {
            if (requested) game.text.tell(player, "rating-unavailable");
            return;
        }
        if (reading.putIfAbsent(id, Boolean.TRUE) != null) return;
        read(id).whenComplete((rank, failure) -> {
            reading.remove(id);
            try {
                game.plugin.getServer().getScheduler().runTask(game.plugin, () -> {
                    if (!player.isOnline()) return;
                    if (rank != null) game.text.tell(player, rank.getDivision().isBlank() ? "rating-placement" : "rating",
                        "rating", rank.getRating(), "division", rank.getDivision());
                    else if (requested) game.text.tell(player, "rating-unavailable");
                });
            } catch (IllegalPluginAccessException disabled) {
                if (game.plugin.isEnabled()) throw disabled;
            }
        });
    }

    private CompletableFuture<ProgressionRank> read(UUID player) {
        return transport.call("ProgressionService", "GetProgressionProfile",
            GetProgressionProfileRequest.newBuilder().setPlayerUuid(player.toString()).setActorUuid(player.toString()).build(),
            GetProgressionProfileResponse.parser(), true).thenApply(response -> response.getProfile().getRanksList().stream()
                .filter(rank -> rank.getGameType().equals("duels") && rank.getMode().equals("ranked")
                    && rank.getSeasonId().equals(response.getProfile().getSeasonId()))
                .findFirst().orElse(null));
    }

    @Override public void close() {
        if (transport != null) transport.close();
    }
}
