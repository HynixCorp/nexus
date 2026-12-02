package us.jcedeno.nexus.woolbattle;

import org.bukkit.block.Block;
import org.bukkit.entity.FishHook;

final class Life {
    final Side side;
    final int seat;
    final Perk perk;
    int remaining;
    long protectedUntil;
    long perkReady;
    long stickReady;
    long arrowReady;
    long windReady;
    boolean rescueUsed;
    boolean respawning;
    FishHook hook;
    Block anchor;

    Life(Side side, int seat, Perk perk, int remaining) {
        this.side = side;
        this.seat = seat;
        this.perk = perk;
        this.remaining = remaining;
    }

    boolean ready(long tick) { return tick >= perkReady; }

    void spawn(long tick, int protectionTicks) {
        protectedUntil = tick + protectionTicks;
        rescueUsed = false;
        clearHook();
    }

    void clearHook() {
        anchor = null;
        // The vanilla hook can expire while the player switches items. Keep a new cast's owner link intact.
        if (hook != null && hook.isValid()) hook.remove();
        hook = null;
    }
}
