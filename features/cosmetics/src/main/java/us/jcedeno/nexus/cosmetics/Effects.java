package us.jcedeno.nexus.cosmetics;

import java.time.Duration;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;

final class Effects implements CosmeticHooks {
    private static final int MAX_OFFLINE_DEATHS = 512;

    enum Activation { PLAYED, LOBBY_ONLY, UNEQUIPPED, COOLDOWN, SUPPRESSED }

    @FunctionalInterface
    interface Emitter {
        boolean emit(UUID source, Player owner, Location at, Catalog.Effect effect, boolean personal, boolean sound);
    }

    private record Trail(Player owner, Projectile projectile, String itemId) {}

    private record Celebration(Player winner, String itemId, long expires) {}

    private final Settings settings;
    private final Catalog catalog;
    private final Loadouts loadouts;
    private final Emitter emitter;
    private final BooleanSupplier lobby;
    private final BooleanSupplier active;
    private final LongSupplier now;
    private final LinkedHashMap<UUID, Catalog.Item> offlineDeaths = new LinkedHashMap<>();
    private final Map<UUID, Trail> projectiles = new HashMap<>();
    private final Map<UUID, Integer> trailsPerPlayer = new HashMap<>();
    private final Map<UUID, Celebration> celebrations = new HashMap<>();
    private final Map<UUID, Location> lastSteps = new HashMap<>();
    private final Map<UUID, Map<Slot, Long>> cooldowns = new HashMap<>();

    Effects(Settings settings, Catalog catalog, Loadouts loadouts, Emitter emitter, BooleanSupplier lobby,
            BooleanSupplier active, LongSupplier now) {
        this.settings = settings;
        this.catalog = catalog;
        this.loadouts = loadouts;
        this.emitter = emitter;
        this.lobby = lobby;
        this.active = active;
        this.now = now;
    }

    @Override
    public void kill(Player killer, Player victim, Location at, boolean finalKill) {
        kill(killer, victim.getUniqueId(), at, finalKill);
    }

    @Override
    public void kill(Player killer, UUID victim, Location at, boolean finalKill) {
        emitEquipped(killer, Slot.KILL_EFFECT, at.clone().add(0, finalKill ? .95 : .5, 0), false);
    }

    @Override
    public void death(Player victim, Location at) {
        emitEquipped(victim, Slot.DEATH_EFFECT, at.clone().add(0, .5, 0), false);
    }

    @Override
    public void death(UUID victim, Location at) {
        var cached = offlineDeaths.remove(victim);
        var item = loadouts.equipped(victim, catalog, Slot.DEATH_EFFECT);
        if (item == null) item = cached;
        if (item != null) emitter.emit(victim, null, at.clone().add(0, .5, 0), item.effect(), false, true);
    }

    @Override
    public void objective(Player actor, Location at, String kind) {
        double height = switch (kind == null ? "" : kind) {
            case "bed" -> .45;
            case "wool" -> .75;
            case "goal" -> 1.15;
            default -> .6;
        };
        emitEquipped(actor, Slot.KILL_EFFECT, at.clone().add(0, height, 0), false);
    }

    @Override
    public void victory(Collection<? extends Player> winners, Duration duration) {
        if (!duration.isPositive()) return;
        var span = Duration.ofNanos(Long.MAX_VALUE / 2);
        long deadline = now.getAsLong() + (duration.compareTo(span) > 0 ? span.toNanos() : duration.toNanos());
        for (Player winner : winners) {
            var item = equipped(winner, Slot.VICTORY);
            if (item == null || !winner.isOnline()) continue;
            celebrations.put(winner.getUniqueId(), new Celebration(winner, item.id(), deadline));
            emitter.emit(winner.getUniqueId(), winner, winner.getLocation().add(0, 1.2, 0), item.effect(), false, true);
        }
    }

    @Override
    public void projectile(Player shooter, Projectile projectile) {
        var item = equipped(shooter, Slot.PROJECTILE_TRAIL);
        UUID id = shooter.getUniqueId();
        if (item == null || !active.getAsBoolean() || projectiles.size() >= settings.trackedProjectiles()
            || trailsPerPlayer.getOrDefault(id, 0) >= settings.trailsPerPlayer()) return;
        var trail = new Trail(shooter, projectile, item.id());
        if (projectiles.putIfAbsent(projectile.getUniqueId(), trail) == null) {
            trailsPerPlayer.merge(id, 1, Integer::sum);
        }
    }

    @Override
    public BlockData cageBlock(Player player) {
        var item = equipped(player, Slot.CAGE);
        return item == null ? CosmeticHooks.super.cageBlock(player) : item.cage().createBlockData();
    }

    void tick(long tick) {
        boolean render = active.getAsBoolean();
        boolean animate = tick % settings.frameTicks() == 0;
        projectiles.values().removeIf(trail -> {
            var projectile = trail.projectile();
            var shooter = trail.owner();
            var item = equipped(shooter, Slot.PROJECTILE_TRAIL);
            if (item == null || !item.id().equals(trail.itemId()) || !projectile.isValid() || projectile.isDead()
                || !shooter.isOnline() || !shooter.getWorld().equals(projectile.getWorld())) {
                forgetTrail(shooter.getUniqueId());
                return true;
            }
            if (render && animate && !projectile.isOnGround()) {
                emitter.emit(shooter.getUniqueId(), shooter, projectile.getLocation(), item.effect(), true, false);
            }
            return false;
        });
        if (celebrations.isEmpty()) return;
        long time = now.getAsLong();
        celebrations.values().removeIf(celebration -> {
            Player winner = celebration.winner();
            var item = equipped(winner, Slot.VICTORY);
            if (time - celebration.expires() >= 0 || !winner.isOnline()
                || item == null || !item.id().equals(celebration.itemId())) return true;
            if (render && tick % settings.victoryTicks() == 0) {
                emitter.emit(winner.getUniqueId(), winner, winner.getLocation().add(0, 1.2, 0), item.effect(), false, false);
            }
            return false;
        });
    }

    void walk(Player player) {
        var item = equipped(player, Slot.WALK_TRAIL);
        UUID id = player.getUniqueId();
        if (item == null || player.isDead() || player.isInvisible() || player.getGameMode() == GameMode.SPECTATOR) {
            lastSteps.remove(id);
            return;
        }
        Location next = player.getLocation();
        Location previous = lastSteps.put(id, next);
        if (previous == null || !next.getWorld().equals(previous.getWorld())) return;
        double distance = next.distanceSquared(previous);
        if (distance > .01 && distance <= 16) {
            emitter.emit(id, player, next.clone().add(0, .1, 0), item.effect(), false, false);
        }
    }

    Activation activate(Player player, Slot slot, long tick) {
        if (!lobby.getAsBoolean()) return Activation.LOBBY_ONLY;
        var item = equipped(player, slot);
        if (item == null) return Activation.UNEQUIPPED;
        var id = player.getUniqueId();
        var times = cooldowns.computeIfAbsent(id, ignored -> new EnumMap<>(Slot.class));
        if (tick < times.getOrDefault(slot, Long.MIN_VALUE)) return Activation.COOLDOWN;
        if (!emitter.emit(id, player, player.getLocation().add(0, 1, 0), item.effect(), false, true)) {
            return Activation.SUPPRESSED;
        }
        times.put(slot, tick + item.cooldownTicks());
        return Activation.PLAYED;
    }

    void invalidateOfflineDeath(UUID player) {
        offlineDeaths.remove(player);
    }

    void quit(UUID player) {
        var death = loadouts.equipped(player, catalog, Slot.DEATH_EFFECT);
        if (death != null) {
            offlineDeaths.put(player, death);
            if (offlineDeaths.size() > MAX_OFFLINE_DEATHS) offlineDeaths.pollFirstEntry();
        }
        projectiles.values().removeIf(trail -> trail.owner().getUniqueId().equals(player));
        trailsPerPlayer.remove(player);
        celebrations.remove(player);
        lastSteps.remove(player);
        cooldowns.remove(player);
    }

    private void forgetTrail(UUID owner) {
        trailsPerPlayer.computeIfPresent(owner, (ignored, count) -> count == 1 ? null : count - 1);
    }

    private Catalog.Item equipped(Player owner, Slot slot) {
        return owner == null ? null : loadouts.equipped(owner.getUniqueId(), catalog, slot);
    }

    private void emitEquipped(Player owner, Slot slot, Location at, boolean personal) {
        var item = equipped(owner, slot);
        if (item != null) emitter.emit(owner.getUniqueId(), owner, at, item.effect(), personal, true);
    }
}
