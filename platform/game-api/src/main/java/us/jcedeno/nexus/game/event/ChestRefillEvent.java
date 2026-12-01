package us.jcedeno.nexus.game.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import us.jcedeno.nexus.game.world.Cuboid;

/** Fired on the server thread after the final chest in a refill pass is stocked. */
public final class ChestRefillEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Cuboid region;
    private final int filled;
    public ChestRefillEvent(Cuboid region, int filled) { this.region = region; this.filled = filled; }
    public Cuboid region() { return region; }
    public int filled() { return filled; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
