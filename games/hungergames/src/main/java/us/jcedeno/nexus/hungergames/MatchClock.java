package us.jcedeno.nexus.hungergames;

/** Time is counted in completed simulation seconds, starting at the end of the pedestal countdown. */
final class MatchClock {
    private final int interval;
    private int elapsed;

    MatchClock(int interval) { this.interval = interval; }

    void advance() { elapsed++; }
    int elapsed() { return elapsed; }
    int generation() { return elapsed / interval; }
    int untilRefill() { return interval - elapsed % interval; }
    boolean refillDue() { return elapsed > 0 && elapsed % interval == 0; }

    boolean deathmatchDue(int alive, int threshold, int deadline) {
        return alive <= threshold || elapsed >= deadline;
    }
}
