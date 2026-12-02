package us.jcedeno.nexus.tntgames;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Assigns competition placements to cohorts eliminated on the same game tick. */
final class Standings {
    private final Set<UUID> eliminated = new HashSet<>();

    void eliminated(UUID id) {
        eliminated.add(id);
    }

    void place(int survivors, BiConsumer<UUID, Integer> record) {
        eliminated.forEach(id -> record.accept(id, survivors + 1));
        eliminated.clear();
    }

}
