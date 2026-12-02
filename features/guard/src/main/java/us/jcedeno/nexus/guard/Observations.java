package us.jcedeno.nexus.guard;

import java.util.Arrays;
import java.util.UUID;

/** Fixed-size state. Sample units are documented alongside the defaults in docs/guard.md. */
final class Observations {
    static final class Level {
        private double vl;
        private int buffer;
        private long last;

        double sample(double value, double limit, int required, double decay, long now) {
            long elapsed = Math.max(0, now - last);
            vl = Math.max(0, vl - elapsed * decay / 1000.0);
            if (elapsed > 3000) buffer = 0;
            last = now;
            if (value <= limit) {
                buffer = Math.max(0, buffer - 1);
                return 0;
            }
            if (++buffer < required) return 0;
            buffer = 0;
            vl = Math.min(100, vl + 1);
            return vl;
        }
    }

    /** Non-overlapping wall-clock windows. Counts cannot grow the backing store. */
    static final class Rate {
        private long start, previous;
        private int count;
        private long min, max;
        long spread;
        double record(long now) {
            if (count == 0 || now - previous > 1000) {
                start = previous = now;
                count = 1;
                min = Long.MAX_VALUE;
                max = 0;
                return -1;
            }
            long interval = now - previous;
            previous = now;
            min = Math.min(min, interval);
            max = Math.max(max, interval);
            if (now - start < 1000) {
                count++;
                return -1;
            }
            double rate = count * 1000.0 / (now - start);
            spread = max - min;
            count = 0;
            return rate;
        }
    }

    /** Number of distinct identities in a server tick, saturating at eight. */
    static final class Targets {
        private final long[] ids = new long[8];
        private long tick = -1;
        private int size;
        int add(long current, long id) {
            int completed = -1;
            if (current != tick) {
                completed = size;
                size = 0;
                tick = current;
            }
            for (int i = 0; i < size; i++) if (ids[i] == id) return completed;
            if (size < ids.length) ids[size++] = id;
            return completed;
        }
    }

    final Rate clock = new Rate(), attacks = new Rate(), places = new Rate(), scaffold = new Rate();
    final Targets victims = new Targets(), broken = new Targets();
    final Level[] levels = new Level[Check.values().length];
    long lastPacketMillis = -1, lastPacket = -1, digKey, digTick = -1;
    double previousX, previousZ;
    boolean wasGround;
    double digSpeed, previousY = Double.NaN, descent, movement;
    int hovering;
    String grimCheck = "";
    final UUID player;

    Observations(UUID player) {
        this.player = player;
        Arrays.setAll(levels, i -> new Level());
    }
}
