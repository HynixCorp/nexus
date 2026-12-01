package us.jcedeno.nexus.uhc.scenario;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** A player has finished scatter or reconnection and is ready for survival rules. */
public final class UhcPlayerReadyEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final ScenarioContext match;
    private final Player player;

    public UhcPlayerReadyEvent(ScenarioContext match, Player player) {
        this.match = match;
        this.player = player;
    }

    public ScenarioContext match() { return match; }
    public Player player() { return player; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
