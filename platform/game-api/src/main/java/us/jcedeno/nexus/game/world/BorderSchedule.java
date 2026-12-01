package us.jcedeno.nexus.game.world;

import java.util.List;
import org.bukkit.WorldBorder;

/** Tick-driven shrink schedule; call tick from the owning phase. Durations and offsets use ticks. */
public final class BorderSchedule {
    public record Step(long atTick, double diameter, long durationTicks) {
        public Step {
            if (atTick < 0 || !Double.isFinite(diameter) || diameter < 1 || durationTicks < 0 || durationTicks > Integer.MAX_VALUE)
                throw new IllegalArgumentException("invalid border step");
        }
    }

    private final WorldBorder border;
    private final List<Step> steps;
    private int next;
    public BorderSchedule(WorldBorder border, List<Step> steps) {
        this.border = border;
        this.steps = List.copyOf(steps);
        long previous = -1;
        for (var step : steps) {
            if (step.atTick() <= previous || step.diameter() > border.getMaxSize()) throw new IllegalArgumentException("invalid border schedule");
            previous = step.atTick();
        }
    }
    public void tick(long elapsed) {
        while (next < steps.size() && steps.get(next).atTick() <= elapsed) {
            var step = steps.get(next++);
            if (step.durationTicks() == 0) border.setSize(step.diameter());
            else border.changeSize(step.diameter(), step.durationTicks());
        }
    }
}
