package us.jcedeno.nexus.bedwars;

/** Death and respawn state for a single entrant, retained over a disconnect. */
final class BedWarsLife {
    private long respawnAt = -1;
    long protectedUntil;
    long milkUntil;
    long shoutAt;
    final BedWarsGear.Loadout loadout = new BedWarsGear.Loadout();

    boolean dead() { return respawnAt >= 0; }
    boolean ready(long tick) { return dead() && tick >= respawnAt; }

    boolean die(boolean hasBed, long tick, int respawnSeconds) {
        if (!hasBed) return false;
        loadout.downgrade();
        milkUntil = 0;
        respawnAt = tick + respawnSeconds * 20L;
        return true;
    }

    long seconds(long tick) { return Math.ceilDiv(Math.max(0, respawnAt - tick), 20); }

    void respawn(long tick, int protectionSeconds) {
        respawnAt = -1;
        protectedUntil = tick + 20L * protectionSeconds;
    }
}
