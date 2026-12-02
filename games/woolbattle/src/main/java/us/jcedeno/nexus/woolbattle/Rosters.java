package us.jcedeno.nexus.woolbattle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.participant.Participant;

final class Rosters {
    private record Group(List<UUID> members, boolean party) {}

    private final LinkedHashMap<UUID, Arrival> arrivals = new LinkedHashMap<>();

    void arrived(Arrival arrival, int teamSize) {
        if (arrival.party().size() <= teamSize) {
            arrivals.remove(arrival.recipient());
            arrivals.put(arrival.recipient(), arrival);
        }
    }

    void departed(UUID recipient) { arrivals.remove(recipient); }

    List<List<UUID>> plan(GameSession session) {
        var unseated = new HashSet<>(session.alive().stream().map(Participant::uuid).toList());
        var groups = new ArrayList<Group>();
        for (var arrival : arrivals.reversed().values()) {
            if (unseated.contains(arrival.recipient())) take(unseated, groups, arrival.party(), true);
        }
        for (var team : session.teams().teams()) {
            take(unseated, groups, team.members().stream().sorted().toList(), false);
        }
        unseated.stream().sorted().forEach(id -> groups.add(new Group(List.of(id), false)));
        int total = session.alive().size();
        int count = Math.min(Side.values().length, total);
        var sides = new ArrayList<List<UUID>>(count);
        for (int i = 0; i < count; i++) sides.add(new ArrayList<>());
        int max = session.teams().teamSize();
        while (true) {
            groups.sort(Comparator.comparingInt((Group group) -> group.members.size()).reversed());
            for (int capacity = Math.ceilDiv(total, count); capacity <= max; capacity++) {
                if (seat(groups, 0, sides, capacity, Math.max(1, total - (count - 1) * capacity))) return sides;
            }
            // Preserve proxy parties ahead of local groups when the seats cannot fit every group intact.
            var split = groups.stream().filter(group -> group.members.size() > 1)
                .min(Comparator.comparing(Group::party).thenComparingInt(group -> group.members.size())).orElseThrow();
            groups.remove(split);
            split.members.forEach(id -> groups.add(new Group(List.of(id), false)));
        }
    }

    private static void take(Set<UUID> unseated, List<Group> groups, List<UUID> members, boolean party) {
        var present = members.stream().filter(unseated::remove).toList();
        if (!present.isEmpty()) groups.add(new Group(present, party));
    }

    private static boolean seat(List<Group> groups, int index, List<List<UUID>> sides, int capacity, int minimum) {
        if (index == groups.size()) return sides.stream().allMatch(side -> side.size() >= minimum);
        var members = groups.get(index).members;
        var tried = new boolean[capacity + 1];
        var ordered = sides.stream().sorted(Comparator.comparingInt(List::size)).toList();
        for (var side : ordered) {
            int size = side.size();
            if (size + members.size() > capacity || tried[size]) continue;
            tried[size] = true;
            side.addAll(members);
            if (seat(groups, index + 1, sides, capacity, minimum)) return true;
            side.subList(size, side.size()).clear();
        }
        return false;
    }
}
