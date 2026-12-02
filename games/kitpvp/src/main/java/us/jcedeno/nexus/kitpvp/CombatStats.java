package us.jcedeno.nexus.kitpvp;

import java.time.Clock;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

final class CombatStats {
    @FunctionalInterface
    interface Sink {
        void add(UUID player, String key, long delta);
    }

    private final Clock clock;
    private final Sink sink;
    private final Set<UUID> played = new HashSet<>();
    private long minute = Long.MIN_VALUE;

    CombatStats(Clock clock, Sink sink) {
        this.clock = clock;
        this.sink = sink;
    }

    void record(Combat.Death death, KitRules.Loadout kit, boolean milestone) {
        if (!death.rewarded()) return;
        long current = Math.floorDiv(clock.instant().getEpochSecond(), 60);
        if (current > minute) {
            played.clear();
            minute = current;
        }
        var victim = death.victim().id();
        var killer = death.killer().id();
        add(victim, "deaths");
        add(killer, "kills");
        sink.add(killer, kit.stat(), 1);
        if (milestone) sink.add(killer, "streak_milestones", 1);
        if (death.bountyClaimed()) sink.add(killer, "bounties_claimed", 1);
        for (var assistant : death.assists()) add(assistant.id(), "assists");
    }

    private void add(UUID player, String key) {
        sink.add(player, key, 1);
        if (played.add(player)) sink.add(player, "games_played", 1);
    }
}
