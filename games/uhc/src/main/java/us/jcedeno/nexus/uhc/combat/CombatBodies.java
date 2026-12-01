package us.jcedeno.nexus.uhc.combat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.plugin.Plugin;

/** Tracks disconnect snapshots and killable mannequins with reference-counted chunk tickets. */
public final class CombatBodies implements AutoCloseable {
    private final Plugin plugin;
    private final Map<UUID, Offline> offline = new HashMap<>();
    private final Map<UUID, UUID> entityOwners = new HashMap<>();
    private final Map<Chunk, Integer> tickets = new HashMap<>();

    /** Creates a body registry scoped to the current match. */
    public CombatBodies(Plugin plugin) { this.plugin = plugin; }

    /** Captures an offline player's inventory and optionally leaves a combat body. */
    public void disconnect(Player player, boolean spawnBody, Component label) {
        UUID owner = player.getUniqueId();
        remove(owner);
        var snapshot = new PlayerSnapshot(player);
        Mannequin mannequin = null;
        Chunk chunk = null;
        if (spawnBody) {
            Location at = snapshot.location();
            mannequin = at.getWorld().spawn(at, Mannequin.class, body -> {
                body.setProfile(ResolvableProfile.resolvableProfile(player.getPlayerProfile()));
                body.customName(label);
                body.setCustomNameVisible(true);
                body.setDescription(Component.empty());
                body.setImmovable(true);
                body.setGravity(false);
                body.setSilent(true);
                body.setPersistent(false);
                var max = body.getAttribute(Attribute.MAX_HEALTH);
                if (max != null) max.setBaseValue(PlayerSnapshot.maxHealth(player));
                body.setHealth(Math.max(1, snapshot.health()));
                EntityEquipment equipment = body.getEquipment();
                equipment.setArmorContents(player.getInventory().getArmorContents());
                equipment.setItemInMainHand(player.getInventory().getItemInMainHand());
                equipment.setItemInOffHand(player.getInventory().getItemInOffHand());
            });
            entityOwners.put(mannequin.getUniqueId(), owner);
            chunk = at.getChunk();
            if (tickets.merge(chunk, 1, Integer::sum) == 1) chunk.addPluginChunkTicket(plugin);
        }
        offline.put(owner, new Offline(snapshot, mannequin, chunk));
    }

    /** Finds the owner of a combat body. */
    public UUID owner(UUID entity) { return entityOwners.get(entity); }

    /** Takes a disconnect snapshot and despawns the body without dropping gear. */
    public Recovery recover(UUID player) {
        Offline entry = remove(player);
        if (entry == null) return null;
        return new Recovery(entry.snapshot(), entry.body() == null ? entry.snapshot().health() : entry.body().getHealth());
    }

    /** Destroys the body and drops the saved inventory exactly once. */
    public PlayerSnapshot eliminate(UUID player, Location destination) {
        Offline entry = remove(player);
        if (entry == null) return null;
        if (destination != null) entry.snapshot().drop(destination);
        return entry.snapshot();
    }

    private Offline remove(UUID player) {
        Offline entry = offline.remove(player);
        if (entry != null && entry.body() != null) {
            entityOwners.remove(entry.body().getUniqueId());
            if (!entry.body().isDead()) entry.body().remove();
            if (tickets.merge(entry.chunk(), -1, Integer::sum) == 0) {
                tickets.remove(entry.chunk());
                entry.chunk().removePluginChunkTicket(plugin);
            }
        }
        return entry;
    }

    @Override
    public void close() { java.util.List.copyOf(offline.keySet()).forEach(this::remove); }

    /** Original inventory and health remaining when the body was removed. */
    public record Recovery(PlayerSnapshot snapshot, double health) {}

    private record Offline(PlayerSnapshot snapshot, Mannequin body, Chunk chunk) {}
}
