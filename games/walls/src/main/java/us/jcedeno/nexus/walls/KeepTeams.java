package us.jcedeno.nexus.walls;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;

/** Pack premades before solo players, keeping small matches spread across keeps. */
final class KeepTeams {
    static Map<UUID, Integer> plan(GameSession session, Map<UUID, String> tickets) {
        Map<String, List<UUID>> groups = new LinkedHashMap<>();
        for (var player : session.alive().stream().sorted(Comparator.comparing(Participant::name)).toList()) {
            UUID id = player.uuid();
            String group = tickets.getOrDefault(id, session.teams().teamOf(id).map(t -> "team/" + t.id()).orElse("solo/" + id));
            groups.computeIfAbsent(group, k -> new ArrayList<>()).add(id);
        }
        Map<UUID, Integer> result = new LinkedHashMap<>();
        int[] sizes = new int[4];
        int limit = session.teams().teamSize();
        for (var group : groups.values().stream().sorted(Comparator.comparingInt((List<UUID> g) -> g.size()).reversed()).toList()) {
            int side = smallest(sizes);
            for (UUID id : group) {
                if (sizes[side] == limit) side = smallest(sizes);
                sizes[side]++;
                result.put(id, side);
            }
        }
        return result;
    }

    private static int smallest(int[] sizes) {
        int side = 0;
        for (int i = 1; i < sizes.length; i++) if (sizes[i] < sizes[side]) side = i;
        return side;
    }

    static void apply(GameSession game, Map<UUID, Integer> sides) {
        sides.keySet().forEach(game.teams()::leave);
        for (int side = 0; side < 4; side++) {
            int current = side;
            var ids = sides.keySet().stream().filter(id -> sides.get(id) == current).toList();
            if (ids.isEmpty()) continue;
            var team = game.teams().create(ids.getFirst());
            ids.forEach(id -> game.teams().join(team, id));
        }
        game.teams().friendlyFire(false);
    }
}
