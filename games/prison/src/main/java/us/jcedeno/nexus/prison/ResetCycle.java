package us.jcedeno.nexus.prison;

/** Cursor starts locked and unlocks only after every replacement was applied. */
final class ResetCycle {
    private final int total, volume, interval, threshold;
    private int cursor, mined;
    private long deadline;

    ResetCycle(int total, int volume, int interval, int depletionPercent) {
        this.total = total;
        this.volume = volume;
        this.interval = interval;
        threshold = depletionPercent;
    }

    boolean locked() { return cursor < total; }
    int cursor() { return cursor; }
    void wrote(long tick) {
        if (++cursor == total) deadline = tick + interval;
    }
    void mined() { mined++; }
    boolean beginIfDue(long tick) {
        if (locked() || tick < deadline && (long)mined * 100 < (long)volume * threshold) return false;
        cursor = mined = 0;
        return true;
    }
}
