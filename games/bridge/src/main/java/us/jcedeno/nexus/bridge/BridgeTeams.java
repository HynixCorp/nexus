package us.jcedeno.nexus.bridge;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;

final class BridgeTeams {
    private final Map<Side, List<Participant>> rosters;
    private final Map<UUID, Side> sides = new HashMap<>();

    private BridgeTeams(Map<Side, List<Participant>> rosters) {
        this.rosters = rosters;
        rosters.forEach((side, roster) -> roster.forEach(p -> sides.put(p.uuid(), side)));
    }

    static BridgeTeams plan(GameSession session) {
        var players = List.copyOf(session.alive());
        var originalTeams = players.stream().map(p -> session.teams().teamOf(p.uuid()).orElse(null)).toList();
        int partition = 0;
        int best = Integer.MAX_VALUE;
        // At most 8 players. Search balanced assignments and preserve the most premade teammate pairs.
        for (int red = 1; red < 1 << players.size(); red += 2) {
            if (Math.abs(players.size() - 2 * Integer.bitCount(red)) > 1) continue;
            int splits = 0;
            for (int i = 0; i < players.size(); i++) {
                if (originalTeams.get(i) == null) continue;
                for (int j = i + 1; j < players.size(); j++) {
                    if (originalTeams.get(i) == originalTeams.get(j) && inRed(red, i) != inRed(red, j)) splits++;
                }
            }
            if (splits < best) {
                partition = red;
                best = splits;
            }
        }
        var rosters = new EnumMap<Side, List<Participant>>(Side.class);
        rosters.put(Side.RED, new ArrayList<>());
        rosters.put(Side.BLUE, new ArrayList<>());
        for (int i = 0; i < players.size(); i++) {
            rosters.get(inRed(partition, i) ? Side.RED : Side.BLUE).add(players.get(i));
        }
        return new BridgeTeams(rosters);
    }

    private static boolean inRed(int mask, int seat) {
        return (mask & (1 << seat)) != 0;
    }

    void apply(GameSession session) {
        // Reconcile the framework's first-game auto-assignment with the two actual sides.
        sides.keySet().forEach(session.teams()::leave);
        for (Side side : Side.values()) {
            List<Participant> roster = roster(side);
            var team = session.teams().create(roster.getFirst().uuid());
            for (Participant player : roster) session.teams().join(team, player.uuid());
        }
        session.teams().friendlyFire(false);
    }

    Side side(UUID uuid) {
        return sides.get(uuid);
    }

    List<Participant> roster(Side side) {
        return rosters.get(side);
    }

    int seat(Side side, UUID player) {
        var roster = roster(side);
        for (int i = 0; i < roster.size(); i++) {
            if (roster.get(i).uuid().equals(player)) return i;
        }
        throw new IllegalArgumentException("Player does not belong to " + side);
    }
}
