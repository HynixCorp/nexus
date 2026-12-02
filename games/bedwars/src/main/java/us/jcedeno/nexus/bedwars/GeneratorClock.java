package us.jcedeno.nexus.bedwars;

/** Tick-based production clock. An interval change takes effect immediately without a burst. */
final class GeneratorClock {
    private final BedWarsSettings.Supply settings;
    private int tier;
    private int interval;
    private long next;

    GeneratorClock(BedWarsSettings.Supply settings) {
        this.settings = settings;
        this.interval = settings.interval(0);
        this.next = interval * 20L;
    }

    boolean advance(long tick, int forgeLevel) {
        int newTier = forgeLevel;
        while (newTier < settings.tierAt().size() && tick >= settings.tierAt().get(newTier) * 20L) newTier++;
        int newInterval = settings.interval(newTier);
        if (newInterval != interval) {
            next = interval == 0 ? tick + newInterval * 20L : Math.min(next, tick + newInterval * 20L);
            interval = newInterval;
        }
        tier = newTier;
        if (interval == 0 || tick < next) return false;
        next = tick + interval * 20L;
        return true;
    }

    int tier() { return tier + 1; }
    long seconds(long tick) { return Math.ceilDiv(Math.max(0, next - tick), 20); }
}
