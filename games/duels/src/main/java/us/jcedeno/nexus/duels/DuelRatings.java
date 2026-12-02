package us.jcedeno.nexus.duels;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.proto.v1.ProgressionRank;

/** Optional public progression read, including across mixed-version deployments. */
final class DuelRatings implements AutoCloseable {
    private final Duels game;
    private final ProgressionClient progression;
    private final Set<UUID> reading = ConcurrentHashMap.newKeySet();

    DuelRatings(Duels game, boolean standalone) {
        this.game = game;
        progression = standalone ? null : ProgressionClient.fromEnvironment(System.getenv());
    }

    void show(Player player, boolean requested) {
        UUID id = game.id(player);
        if (progression == null) {
            if (requested) game.text.tell(player, "rating-unavailable");
            return;
        }
        if (!reading.add(id)) return;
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
        return progression.getProfile(player, player).thenApply(profile -> profile.getRanksList().stream()
                .filter(rank -> rank.getGameType().equals("duels") && rank.getMode().equals("ranked")
                    && rank.getSeasonId().equals(profile.getSeasonId()))
                .findFirst().orElse(null));
    }

    @Override public void close() {
        if (progression != null) progression.close();
    }
}
