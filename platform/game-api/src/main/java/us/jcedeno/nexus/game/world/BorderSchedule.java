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

    /** A radius held at its starting value, then reduced linearly to the final radius. */
    public record Shrink(int startRadius, int finalRadius, int holdSeconds, int shrinkSeconds) {
        public Shrink {
            if (finalRadius < 1 || startRadius <= finalRadius || holdSeconds < 0 || shrinkSeconds < 1)
                throw new IllegalArgumentException("Invalid border schedule");
        }

        public long startsAt() { return holdSeconds * 20L; }
        public long endsAt() { return startsAt() + shrinkSeconds * 20L; }

        /** Computes the expected radius at an elapsed game tick. */
        public double radiusAt(long tick) {
            double progress = Math.clamp((tick - (double) startsAt()) / (shrinkSeconds * 20.0), 0, 1);
            return Math.fma(finalRadius - startRadius, progress, startRadius);
        }

        /** Applies starting and shrinking diameters when the owning phase advances the schedule. */
        public BorderSchedule bind(WorldBorder border) {
            border.setSize(startRadius * 2.0);
            return new BorderSchedule(border, List.of(new Step(startsAt(), finalRadius * 2.0, shrinkSeconds * 20L)));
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
