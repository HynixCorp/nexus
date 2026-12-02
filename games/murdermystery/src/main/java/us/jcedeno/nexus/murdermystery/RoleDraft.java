package us.jcedeno.nexus.murdermystery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

/** Weights only reflect the rounds an entrant has played in this in-memory session. */
final class RoleDraft {
    enum Role {
        MURDERER, DETECTIVE, INNOCENT, INFECTED, SURVIVOR, ASSASSIN;

        boolean law() {
            return this == DETECTIVE || this == INNOCENT;
        }

        boolean knife() {
            return this == MURDERER || this == ASSASSIN || this == INFECTED;
        }
    }

    private static final int MAX_WEIGHT = 8;
    private final Map<Role, Map<UUID, Integer>> skips = new HashMap<>();
    private final RandomGenerator random;

    RoleDraft(RandomGenerator random) {
        this.random = random;
    }

    Map<UUID, Role> deal(Mode mode, List<UUID> entrants) {
        if (entrants.size() < mode.minimum || entrants.stream().distinct().count() != entrants.size()) {
            throw new IllegalArgumentException("Invalid Murder Mystery roster");
        }
        var remaining = new ArrayList<>(entrants);
        var roles = new LinkedHashMap<UUID, Role>();
        switch (mode) {
            case CLASSIC, DOUBLE_UP -> {
                int count = mode == Mode.CLASSIC ? 1 : 2;
                draw(Role.MURDERER, count, remaining, roles);
                draw(Role.DETECTIVE, count, remaining, roles);
                remaining.forEach(id -> roles.put(id, Role.INNOCENT));
            }
            case INFECTION -> {
                draw(Role.INFECTED, 1, remaining, roles);
                remaining.forEach(id -> roles.put(id, Role.SURVIVOR));
            }
            case ASSASSINS -> remaining.forEach(id -> roles.put(id, Role.ASSASSIN));
        }
        return roles;
    }

    private void draw(Role role, int seats, List<UUID> entrants, Map<UUID, Role> roles) {
        var history = skips.computeIfAbsent(role, ignored -> new HashMap<>());
        for (int seat = 0; seat < seats; seat++) {
            int roll = random.nextInt(entrants.stream().mapToInt(id -> weight(role, id)).sum());
            int index = 0;
            while ((roll -= weight(role, entrants.get(index))) >= 0) {
                index++;
            }
            UUID selected = entrants.remove(index);
            roles.put(selected, role);
            history.remove(selected);
        }
        entrants.forEach(id -> history.compute(id, (key, previous) -> Math.min(MAX_WEIGHT, weight(role, key) + 1)));
    }

    int weight(Role role, UUID id) {
        return skips.getOrDefault(role, Map.of()).getOrDefault(id, 1);
    }
}
