package us.jcedeno.nexus.core.cosmetics;

import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * Moments in a game where a player's equipped cosmetics play.
 *
 * <p>Games call these hooks; the {@code nexus-cosmetics} plugin registers the implementation with
 * Bukkit's {@link org.bukkit.plugin.ServicesManager}. Without it, or for a player with nothing
 * equipped, every hook keeps the vanilla behaviour described on each method.
 *
 * <p>Cosmetics never change gameplay. Implementations only add particles, sounds, display entities,
 * titles and other visuals, must not block the main thread, and must not alter damage, drops,
 * movement, collision or anything else that affects the outcome of a match.
 *
 * <p>Obtain it with {@link #get()} or {@code NexusApi.get().cosmetics()} on every call rather than
 * caching it, so a reloaded cosmetics plugin takes effect.
 */
public interface CosmeticHooks {

    /** Keeps vanilla behaviour for every hook. */
    CosmeticHooks NONE = new CosmeticHooks() {};

    /**
     * A player killed another player.
     *
     * @param killer the credited killer
     * @param victim the player who died or was eliminated
     * @param at     where the victim died
     * @param finalKill true when the victim cannot respawn (a final kill or an elimination)
     */
    default void kill(Player killer, Player victim, Location at, boolean finalKill) {}

    /**
     * A player died or was eliminated, whether or not anyone gets the kill.
     *
     * @param victim the player who died
     * @param at     where they died
     */
    default void death(Player victim, Location at) {}

    /**
     * A player killed a disconnected participant, such as a UHC combat body.
     *
     * @param killer the credited killer
     * @param victim the disconnected participant's UUID
     * @param at where the body died
     * @param finalKill true when the victim is eliminated
     */
    default void kill(Player killer, UUID victim, Location at, boolean finalKill) {}

    /**
     * A disconnected participant died, whether or not anyone gets the kill.
     *
     * @param victim the disconnected participant's UUID
     * @param at where the body died
     */
    default void death(UUID victim, Location at) {}

    /**
     * The match ended. Winners celebrate for {@code duration}; the game recycles the server afterwards.
     *
     * @param winners  players on the winning side who are still online
     * @param duration how long the celebration may run
     */
    default void victory(Collection<? extends Player> winners, Duration duration) {}

    /**
     * A player launched a projectile (arrow, trident, snowball, egg, wind charge, ...). Implementations
     * may attach a trail that stops when the projectile is removed.
     */
    default void projectile(Player shooter, Projectile projectile) {}

    /**
     * A player destroyed or scored on an objective, such as a Bed Wars bed or a Bridge goal.
     *
     * @param actor the player credited with the objective
     * @param at    the objective's location
     * @param kind  a game-defined id such as {@code "bed"}, {@code "goal"} or {@code "wool"}
     */
    default void objective(Player actor, Location at, String kind) {}

    /**
     * The block a game builds a player's spawn cage or pod from. Games keep the cage's shape and
     * size; only the material changes, and implementations must return a full, solid, non-interactive
     * block so the cage holds the player exactly like glass.
     *
     * @param player the player who will stand in the cage
     * @return the block data to build the cage from; vanilla is glass
     */
    default BlockData cageBlock(Player player) {
        return Material.GLASS.createBlockData();
    }

    /**
     * Resolves the registered implementation.
     *
     * @return the cosmetics plugin's hooks, or {@link #NONE} when it is not installed
     */
    static CosmeticHooks get() {
        RegisteredServiceProvider<CosmeticHooks> registration =
                Bukkit.getServicesManager().getRegistration(CosmeticHooks.class);
        return registration == null ? NONE : registration.getProvider();
    }
}
