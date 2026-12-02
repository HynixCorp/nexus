package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Match-local cage seats. Retained seats survive reconnects and preserve team identity after elimination. */
final class CageRoster {
    record Seat(int cage, int position) {}

    private final int cages;
    private final int size;
    private final LinkedHashMap<UUID, Seat> seats = new LinkedHashMap<>();

    CageRoster(int cages, int size) {
        this.cages = cages;
        this.size = size;
    }

    void initialize(List<List<UUID>> parties, Set<UUID> online) {
        var leftovers = new ArrayList<UUID>();
        var groups = parties.stream().sorted(java.util.Comparator
            .comparingInt((List<UUID> party) -> party.size()).reversed()).toList();
        for (List<UUID> party : groups) {
            int cage = party.size() > 1 && party.size() <= size ? cageFor(party.size()) : -1;
            if (cage < 0) {
                leftovers.addAll(party);
                continue;
            }
            for (UUID player : party) seats.put(player, freeSeat(cage));
        }
        for (UUID player : leftovers) {
            assign(player);
        }
        Set<Integer> onlineCages = groups(online);
        if (onlineCages.size() == 1 && online.size() > 1) {
            UUID split = seats.sequencedKeySet().reversed().stream().filter(online::contains).findFirst().orElseThrow();
            int target = onlineCages.contains(0) ? 1 : 0;
            Seat vacancy = freeSeat(target);
            if (vacancy == null) {
                UUID swap = seats.entrySet().stream().filter(entry -> entry.getValue().cage == target)
                    .findFirst().orElseThrow().getKey();
                vacancy = seats.put(swap, seat(split));
            }
            seats.put(split, vacancy);
        }
    }

    void retain(Set<UUID> retained) {
        seats.keySet().retainAll(retained);
    }

    Seat assign(UUID player) {
        return seats.computeIfAbsent(player, ignored -> {
            for (int cage = 0; cage < cages; cage++) {
                Seat seat = freeSeat(cage);
                if (seat != null) {
                    return seat;
                }
            }
            throw new IllegalStateException("All SkyWars cages are full");
        });
    }

    Seat seat(UUID player) {
        return seats.get(player);
    }

    boolean teammates(UUID first, UUID second) {
        Seat firstSeat = seat(first);
        Seat secondSeat = seat(second);
        return firstSeat != null && secondSeat != null && firstSeat.cage == secondSeat.cage;
    }

    Set<Integer> groups(Set<UUID> members) {
        var groups = new HashSet<Integer>();
        for (UUID member : members) {
            Seat seat = seat(member);
            if (seat != null) {
                groups.add(seat.cage);
            }
        }
        return groups;
    }

    private int cageFor(int players) {
        int fittingCage = -1;
        for (int cage = 0; cage < cages; cage++) {
            int index = cage;
            long occupants = seats.values().stream().filter(seat -> seat.cage() == index).count();
            if (occupants == 0) return cage;
            if (occupants + players <= size && fittingCage < 0) fittingCage = cage;
        }
        return fittingCage;
    }

    private Seat freeSeat(int cage) {
        for (int position = 0; position < size; position++) {
            var seat = new Seat(cage, position);
            if (!seats.containsValue(seat)) {
                return seat;
            }
        }
        return null;
    }
}
