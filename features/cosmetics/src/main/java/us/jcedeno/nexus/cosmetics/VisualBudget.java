package us.jcedeno.nexus.cosmetics;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleSupplier;

final class VisualBudget {
    private final Settings settings;
    private final Map<UUID, Integer> emitted = new HashMap<>();
    private final Map<UUID, Integer> received = new HashMap<>();
    private final Set<UUID> spawned = new HashSet<>();
    private int particles;
    private long tick = Long.MIN_VALUE;
    private boolean active;

    VisualBudget(Settings settings) {
        this.settings = settings;
    }

    boolean start(long currentTick, DoubleSupplier tps) {
        if (tick != currentTick) {
            tick = currentTick;
            active = tps.getAsDouble() >= settings.minimumTps();
            particles = 0;
            emitted.clear();
            received.clear();
            spawned.clear();
        }
        return active;
    }

    int particles(UUID source, UUID viewer, int requested) {
        if (!active) return 0;
        int fromSource = emitted.getOrDefault(source, 0);
        int toViewer = received.getOrDefault(viewer, 0);
        int personal = settings.particlesPerPlayer() - Math.max(fromSource, toViewer);
        int allowed = Math.min(requested, Math.min(personal, settings.particlesPerTick() - particles));
        if (allowed > 0) {
            emitted.put(source, fromSource + allowed);
            received.put(viewer, toViewer + allowed);
            particles += allowed;
        }
        return Math.max(0, allowed);
    }

    boolean hasParticles(UUID source) {
        return active && particles < settings.particlesPerTick()
            && emitted.getOrDefault(source, 0) < settings.particlesPerPlayer();
    }

    boolean display(UUID owner, int currentForOwner, int currentTotal) {
        return active && currentForOwner < settings.displaysPerPlayer() && currentTotal < settings.displaysTotal()
            && spawned.size() < settings.displaySpawnsPerTick() && spawned.add(owner);
    }
}
