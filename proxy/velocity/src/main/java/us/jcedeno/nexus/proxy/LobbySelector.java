package us.jcedeno.nexus.proxy;

import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import us.jcedeno.nexus.proto.v1.*;

/** Orders eligible lobbies using network-wide occupancy and hard joinability first. */
final class LobbySelector {
    static Optional<String> choose(Collection<Server> servers, Map<String, InstanceHeartbeat> live,
                                   String fleet, String game, int softCapacity, Set<String> excluded) {
        record Candidate(String id, int tier, int players) {}
        return servers.stream()
                .filter(s -> !excluded.contains(s.getId()) && s.getPhase() == ServerPhase.SERVER_PHASE_READY)
                .filter(s -> s.getKind() == ServerKind.SERVER_KIND_LOBBY || s.getKind() == ServerKind.SERVER_KIND_LIMBO)
                .map(s -> {
                    var hb = live.get(s.getId());
                    int online = hb == null ? s.getOnlinePlayers() : hb.getPlayersCount();
                    boolean open = hb == null ? s.getMaxPlayers() <= 0 || online < s.getMaxPlayers() : hb.getOpenSlots() > 0;
                    boolean limbo = s.getKind() == ServerKind.SERVER_KIND_LIMBO;
                    int tier = limbo ? 2
                            : ((!fleet.isBlank() && !fleet.equals(s.getFleet())) || !game.equals(s.getGameType())) ? 1 : 0;
                    return new Candidate(s.getId(), open && (limbo || online < softCapacity) ? tier : 10, online);
                })
                .filter(c -> c.tier() < 10)
                .min(Comparator.comparingInt(Candidate::tier).thenComparingInt(Candidate::players)
                        .thenComparing(Candidate::id)).map(Candidate::id);
    }

    private LobbySelector() {}
}
