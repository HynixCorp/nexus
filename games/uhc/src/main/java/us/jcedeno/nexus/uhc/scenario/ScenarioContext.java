package us.jcedeno.nexus.uhc.scenario;

import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.uhc.ui.UhcText;

/** What a scenario may access. Extend (do not replace) as the UHC core grows. */
public interface ScenarioContext {
    Plugin plugin();
    GameSession session();
    UhcText text();
    /** True after the game started (scatter finished). */
    boolean started();
    /** True once PvP is enabled. */
    boolean pvpEnabled();
    /** Seconds since the game started. */
    long elapsedSeconds();
    /** Whether this is one of the current match dimensions. */
    boolean matchWorld(World world);
    Optional<World> dimension(World.Environment environment);
    /** Whether this player can participate in survival gameplay now. */
    boolean playing(Player player);
    /** Active combat-body owner, or null for any other entity. */
    UUID combatBodyOwner(UUID entity);
    /** The existing shared inventory, without allocating a new backpack. */
    Optional<Inventory> backpack(Team team);
    /** Closes views that require the Backpacks scenario. */
    void closeScenarioBackpacks();
    /** Current border diameter in blocks, when the dimension belongs to this match. */
    default java.util.OptionalDouble borderSize(World world) {
        return matchWorld(world) ? java.util.OptionalDouble.of(world.getWorldBorder().getSize())
                : java.util.OptionalDouble.empty();
    }
    /** Current border center for the given match dimension. */
    default Optional<Location> borderCenter(World world) {
        return matchWorld(world) ? Optional.of(world.getWorldBorder().getCenter()) : Optional.empty();
    }
    /** Creates a head with the same healing and stat behavior as the crafted item. */
    ItemStack goldenHead();
}
