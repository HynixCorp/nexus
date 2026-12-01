package us.jcedeno.nexus.uhc.combat;

import java.util.List;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;

/** Synchronous loot processing for an in-match player death or a slain combat body. */
public final class UhcDeathLootEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final ScenarioContext match;
    private final Location location;
    private final Participant victim;
    private final Participant killer;
    private final List<ItemStack> drops;

    public UhcDeathLootEvent(ScenarioContext match, Location location, Participant victim,
                             Participant killer, List<ItemStack> drops) {
        this.match = match;
        this.location = location.clone();
        this.victim = victim;
        this.killer = killer;
        this.drops = drops;
    }

    public ScenarioContext match() { return match; }
    public Location location() { return location.clone(); }
    public Participant victim() { return victim; }
    public Optional<Participant> killer() { return Optional.ofNullable(killer); }

    /** Items still destined for the ground. Listeners may add, replace or remove them. */
    public List<ItemStack> drops() { return drops; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
