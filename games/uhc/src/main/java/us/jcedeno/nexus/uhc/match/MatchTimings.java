package us.jcedeno.nexus.uhc.match;

/** Fixed-memory timings for recent UHC work on the server thread. */
public final class MatchTimings {
    private final long[] samples = new long[1200];
    private long total;
    private int cursor;
    private int count;

    /** Adds one measured duration in nanoseconds. */
    public void add(long nanos) {
        total += nanos - samples[cursor];
        samples[cursor] = nanos;
        cursor = (cursor + 1) % samples.length;
        count = Math.min(count + 1, samples.length);
    }

    /** Discards every retained sample. */
    public void reset() {
        java.util.Arrays.fill(samples, 0);
        total = 0;
        cursor = 0;
        count = 0;
    }

    /** Mean of the retained samples in milliseconds. */
    public double meanMillis() { return count == 0 ? 0 : total / (count * 1_000_000.0); }

    /** Slowest retained sample in milliseconds. Intended for on-demand diagnostics. */
    public double maxMillis() {
        long max = 0;
        for (int i = 0; i < count; i++) max = Math.max(max, samples[i]);
        return max / 1_000_000.0;
    }
}
