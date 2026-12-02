package us.jcedeno.nexus.races;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class RaceRound {
    enum Progress { IGNORED, CHECKPOINT, LAP, FINISH }

    record Finish(UUID player, int place, long elapsedMs) {}

    static final class Entry {
        final boolean trapper;
        int checkpoint;
        int laps;
        long lastInput;
        boolean warned;
        boolean lost;
        boolean finished;

        Entry(boolean trapper, long start) {
            this.trapper = trapper;
            lastInput = start;
        }

        boolean active() { return !lost && !finished; }
    }

    private final Map<UUID, Entry> entries = new HashMap<>();
    private final List<Finish> order = new ArrayList<>();
    private final int gates;
    private final int laps;
    private final long started;
    private long closes;

    RaceRound(List<UUID> roster, Set<UUID> trappers, int gates, int laps, long started, long duration) {
        this.gates = gates;
        this.laps = laps;
        this.started = started;
        closes = started + duration;
        roster.forEach(id -> entries.put(id, new Entry(trappers.contains(id), started)));
    }

    Entry entry(UUID id) { return entries.get(id); }
    List<Finish> order() { return List.copyOf(order); }
    long remaining(long tick) { return Math.max(0, closes - tick); }

    Progress pass(UUID id, int gate, long tick, long elapsedMs, long finishWindow) {
        var entry = entries.get(id);
        if (entry == null || !entry.active() || entry.trapper || tick >= closes || gate != entry.checkpoint) {
            return Progress.IGNORED;
        }
        if (++entry.checkpoint < gates) return Progress.CHECKPOINT;
        entry.checkpoint = 0;
        if (++entry.laps < laps) return Progress.LAP;
        entry.finished = true;
        order.add(new Finish(id, order.size() + 1, Math.max(1, elapsedMs)));
        if (order.size() == 1) closes = Math.min(closes, tick + finishWindow);
        return Progress.FINISH;
    }

    boolean hasRunners() {
        return entries.values().stream().anyMatch(entry -> !entry.trapper && entry.active());
    }

    boolean hasTrappers() {
        return entries.values().stream().anyMatch(entry -> entry.trapper && entry.active());
    }

    void input(UUID id, long tick) {
        var entry = entries.get(id);
        if (entry == null || !entry.active()) return;
        entry.lastInput = tick;
        entry.warned = false;
    }

    boolean canActivate(UUID id, long tick) {
        var entry = entries.get(id);
        return entry != null && entry.trapper && entry.active() && tick >= started && tick < closes;
    }
}
