package us.jcedeno.nexus.uhc.combat;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;

/** Tracks disconnect snapshots and killable mannequins with reference-counted chunk tickets. */
public final class CombatBodies implements AutoCloseable {
    private final Map<UUID, Offline> offline = new HashMap<>();
    private final Map<UUID, UUID> entityOwners = new HashMap<>();
    private final Map<Chunk, Integer> tickets = new HashMap<>();
    private final Set<Chunk> forceLoaded = new HashSet<>();

    /** Captures an offline player's inventory and optionally leaves a combat body. */
    public void disconnect(Player player, boolean spawnBody, Component label) {
        var snapshot = new PlayerSnapshot(player);
        disconnect(player.getUniqueId(), snapshot, snapshot.health(), snapshot.location(), spawnBody, label);
    }

    /** Returns an interrupted recovery to offline state using the still-authoritative snapshot. */
    public void disconnect(UUID owner, PlayerSnapshot snapshot, double health, Location position,
                           boolean spawnBody, Component label) {
        remove(owner);
        Mannequin mannequin = null;
        Chunk chunk = null;
        if (spawnBody && position.getWorld().isChunkLoaded(position.getBlockX() >> 4, position.getBlockZ() >> 4)) {
            mannequin = position.getWorld().spawn(position, Mannequin.class, body -> {
                body.setProfile(ResolvableProfile.resolvableProfile(snapshot.profile()));
                body.customName(label);
                body.setCustomNameVisible(true);
                body.setDescription(Component.empty());
                body.setImmovable(true);
                body.setGravity(false);
                body.setSilent(true);
                body.setPersistent(false);
                var max = body.getAttribute(Attribute.MAX_HEALTH);
                if (max != null) max.setBaseValue(snapshot.maxHealth());
                body.setHealth(Math.clamp(health, 1, snapshot.maxHealth()));
                snapshot.equip(body.getEquipment());
            });
            entityOwners.put(mannequin.getUniqueId(), owner);
            chunk = position.getChunk();
            if (tickets.merge(chunk, 1, Integer::sum) == 1 && !chunk.isForceLoaded()) {
                chunk.setForceLoaded(true);
                forceLoaded.add(chunk);
            }
        }
        offline.put(owner, new Offline(snapshot, position.clone(), mannequin, chunk, health));
    }

    /** Restores saved gear immediately and spawns an offline body after its chunk is ready. */
    public void restore(UUID owner, PlayerSnapshot snapshot, double health, boolean spawnBody, Component label) {
        Location at = snapshot.location();
        disconnect(owner, snapshot, health, at, false, label);
        if (!spawnBody) return;
        Offline pending = offline.get(owner);
        at.getWorld().getChunkAtAsync(at, false).whenComplete((chunk, error) -> {
            if (error == null && chunk != null && offline.get(owner) == pending) {
                disconnect(owner, snapshot, pending.health(), at, true, label);
            }
        });
    }

    /** Reads authoritative offline state without removing it. */
    public Recovery snapshot(UUID player) {
        Offline entry = offline.get(player);
        if (entry == null) return null;
        double health = entry.body() == null ? entry.health() : entry.body().getHealth();
        return new Recovery(entry.snapshot(), entry.location().clone(), health);
    }

    /** Whether this player left an attackable body behind. */
    public boolean hasBody(UUID player) {
        Offline entry = offline.get(player);
        return entry != null && entry.body() != null;
    }

    /** Number of attackable bodies currently loaded. */
    public int bodyCount() { return entityOwners.size(); }

    /** Finds the owner of a combat body. */
    public UUID owner(UUID entity) { return entityOwners.get(entity); }

    /** Takes a disconnect snapshot and despawns the body without dropping gear. */
    public Recovery recover(UUID player) {
        Recovery recovered = snapshot(player);
        remove(player);
        return recovered;
    }

    /** Removes a body and takes ownership of its inventory for death-loot processing. */
    public PlayerSnapshot eliminate(UUID player) {
        Offline entry = remove(player);
        return entry == null ? null : entry.snapshot();
    }

    /** Returns where the player logged out, without loading a chunk. */
    public Location location(UUID player) {
        Offline entry = offline.get(player);
        return entry == null ? null : entry.location().clone();
    }

    /** Applies the final heal to disconnected players as well as online ones. */
    public void heal(UUID player) {
        Offline entry = offline.get(player);
        if (entry == null) return;
        double maxHealth = entry.snapshot().maxHealth();
        if (entry.body() != null && !entry.body().isDead()) entry.body().setHealth(maxHealth);
        offline.put(player, new Offline(entry.snapshot(), entry.location(), entry.body(), entry.chunk(), maxHealth));
    }

    private Offline remove(UUID player) {
        Offline entry = offline.remove(player);
        if (entry != null && entry.body() != null) {
            entityOwners.remove(entry.body().getUniqueId());
            if (!entry.body().isDead()) entry.body().remove();
            if (tickets.merge(entry.chunk(), -1, Integer::sum) == 0) {
                tickets.remove(entry.chunk());
                if (forceLoaded.remove(entry.chunk())) entry.chunk().setForceLoaded(false);
            }
        }
        return entry;
    }

    @Override
    public void close() { java.util.List.copyOf(offline.keySet()).forEach(this::remove); }

    /** Original inventory and health remaining when the body was removed. */
    public record Recovery(PlayerSnapshot snapshot, Location location, double health) {}

    private record Offline(PlayerSnapshot snapshot, Location location, Mannequin body, Chunk chunk, double health) {}
}
