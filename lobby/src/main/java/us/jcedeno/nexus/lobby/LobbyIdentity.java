package us.jcedeno.nexus.lobby;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.PlayerRef;

/** Resolves server owners, whitelist members and invitees without synchronous profile lookups. */
final class LobbyIdentity {
    private static final int CACHE_LIMIT = 512;
    private static final long CACHE_MILLIS = 300_000;
    private final LobbyPlugin plugin;
    private final Map<String, CachedName> names = new LinkedHashMap<>();

    private record CachedName(String name, long expiresAt) {}

    LobbyIdentity(LobbyPlugin plugin) {
        this.plugin = plugin;
    }

    String display(String id, String fallback) {
        if (id.isBlank()) return fallback;
        Player online = LobbyPlayers.online(id);
        if (online != null) return online.getName();
        CachedName cached = names.get(id);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached.name();
        if (names.size() >= CACHE_LIMIT) names.remove(names.keySet().iterator().next());
        String abbreviated = id.substring(0, Math.min(8, id.length()));
        CachedName pending = new CachedName(abbreviated, System.currentTimeMillis() + CACHE_MILLIS);
        names.put(id, pending);
        plugin.backend.rpc().getProfile(id).whenComplete((profile, error) -> plugin.main(() -> {
            if (names.get(id) == pending && error == null && !profile.getName().isBlank()) {
                names.put(id, new CachedName(profile.getName(), System.currentTimeMillis() + CACHE_MILLIS));
            }
        }));
        return abbreviated;
    }

    CompletableFuture<Optional<PlayerRef>> lookup(String input) {
        String name = input.strip();
        boolean javaName = name.matches("[A-Za-z0-9_]{1,16}");
        if (!javaName && !name.matches("[.+~!][\\p{L}\\p{N}\\p{M}_]{1,15}")) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        Player player = Bukkit.getPlayerExact(name);
        if (player != null) return CompletableFuture.completedFuture(Optional.of(LobbyPlayers.ref(player)));
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null && cached.getName() != null) {
            return CompletableFuture.completedFuture(Optional.of(PlayerRef.newBuilder()
                .setUuid(cached.getUniqueId().toString()).setName(cached.getName()).build()));
        }
        if (!javaName) return CompletableFuture.completedFuture(Optional.empty());
        return Bukkit.createProfile(name).update().thenApply(profile ->
            profile.getId() == null || profile.getName() == null ? Optional.empty()
                : Optional.of(PlayerRef.newBuilder().setUuid(profile.getId().toString()).setName(profile.getName()).build()));
    }
}
