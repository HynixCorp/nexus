package us.jcedeno.nexus.lobby;

import com.google.protobuf.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.RecordParkourTimeRequest;
import us.jcedeno.nexus.proto.v1.RecordParkourTimeResponse;

/** Runs the jump course and stores best times in the lobby world's player data. */
final class LobbyParkour implements Listener, AutoCloseable {
    private final LobbyPlugin plugin;
    private final ConnectTransport progression;
    private final Map<UUID, ParkourRun> runs = new HashMap<>();
    private final Map<UUID, Object> starting = new HashMap<>();
    private final Map<UUID, Location> recoveries = new HashMap<>();
    private final Map<Location, Material> placed = new HashMap<>();
    private List<Location> course = List.of();
    private NamespacedKey bestKey;
    private String courseId;
    private double radius;
    private double fallDistance;

    LobbyParkour(LobbyPlugin plugin, ControlPlaneAccess access) {
        this.plugin = plugin;
        progression = access == null ? null : new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(8));
        reload();
    }

    void reload() {
        stop();
        var config = plugin.getConfig().getConfigurationSection("parkour");
        if (config == null || !config.getBoolean("enabled", true)) return;
        String id = config.getString("id", "lobby");
        if (!id.matches("[a-z0-9_-]{1,32}")) return;
        radius = Math.clamp(config.getDouble("checkpoint-radius", 0.8), 0.25, 2.0);
        fallDistance = Math.clamp(config.getDouble("fall-distance", 4), 2, 32);
        var points = config.getConfigurationSection("points");
        if (points == null) return;
        var positions = new ArrayList<Location>();
        var start = plugin.world.location(points.getConfigurationSection("start"));
        var finish = plugin.world.location(points.getConfigurationSection("finish"));
        if (start == null || finish == null || finish.getWorld() != start.getWorld()) return;
        positions.add(start);
        var checkpoints = points.getConfigurationSection("checkpoints");
        if (checkpoints != null) {
            for (String name : checkpoints.getKeys(false)) {
                Location at = plugin.world.location(checkpoints.getConfigurationSection(name));
                if (at == null || at.getWorld() != start.getWorld() || positions.size() >= 32) return;
                positions.add(at);
            }
        }
        positions.add(finish);
        course = List.copyOf(positions);
        courseId = id;
        bestKey = new NamespacedKey(plugin, "parkour/" + id + "/best_ms");
    }

    void start(Player player) {
        if (course.isEmpty() || player.getGameMode() != GameMode.ADVENTURE) {
            plugin.ui.say(player, "parkour.unavailable");
            return;
        }
        quit(player);
        UUID id = player.getUniqueId();
        Object token = new Object();
        starting.put(id, token);
        var chunks = course.stream().map(at -> at.getWorld().getChunkAtAsync(at.getBlockX() >> 4, at.getBlockZ() >> 4))
            .toArray(CompletableFuture<?>[]::new);
        plugin.receive(player, CompletableFuture.allOf(chunks), ignored -> {
            if (starting.get(id) != token) return;
            if (!prepare()) {
                starting.remove(id);
                plugin.ui.say(player, "parkour.unavailable");
                return;
            }
            plugin.receive(player, player.teleportAsync(course.getFirst()), success -> {
                if (!starting.remove(id, token) || !success || player.getGameMode() != GameMode.ADVENTURE) return;
                runs.put(id, new ParkourRun(System.nanoTime(), course.size() - 1));
                player.setAllowFlight(false);
                player.setFallDistance(0);
                player.setVelocity(new Vector());
                plugin.ui.say(player, "parkour.started");
            }, error -> startFailed(player, token));
        }, error -> startFailed(player, token));
    }

    private void startFailed(Player player, Object token) {
        if (starting.remove(player.getUniqueId(), token)) plugin.ui.say(player, "parkour.unavailable");
    }

    private boolean prepare() {
        if (!plugin.getConfig().getBoolean("parkour.generate-platforms", false)) return true;
        Material block = Material.matchMaterial(plugin.getConfig().getString("parkour.platform-material", "CUT_COPPER"));
        if (block == null || !block.isSolid()) return false;
        for (Location position : course) {
            if (!position.getWorld().isChunkLoaded(position.getBlockX() >> 4, position.getBlockZ() >> 4)
                || !position.getBlock().isPassable() || !position.clone().add(0, 1, 0).getBlock().isPassable()) return false;
            Material ground = position.clone().subtract(0, 1, 0).getBlock().getType();
            if (!ground.isAir() && !ground.isSolid()) return false;
        }
        for (Location position : course) {
            Block floor = position.clone().subtract(0, 1, 0).getBlock();
            if (floor.getType().isAir()) {
                placed.put(floor.getLocation(), block);
                floor.setType(block, false);
            }
        }
        return true;
    }

    boolean running(Player player) {
        return runs.containsKey(player.getUniqueId());
    }

    Location move(Player player, Location feet) {
        ParkourRun run = runs.get(player.getUniqueId());
        if (run == null) return null;
        if (player.isFlying() || player.isGliding() || player.isInsideVehicle() || player.getGameMode() != GameMode.ADVENTURE
            || feet.getWorld() != course.getFirst().getWorld()) {
            quit(player);
            return null;
        }
        Location current = course.get(run.checkpoint());
        if (feet.getY() < current.getY() - fallDistance) {
            player.setFallDistance(0);
            player.setVelocity(new Vector());
            Location recovery = current.clone();
            recoveries.put(player.getUniqueId(), recovery);
            plugin.main(() -> recoveries.remove(player.getUniqueId(), recovery));
            return recovery;
        }
        Location next = course.get(run.checkpoint() + 1);
        if (Math.abs(feet.getY() - next.getY()) > 0.35 || feet.distanceSquared(next) > radius * radius
            || !feet.clone().subtract(0, 0.1, 0).getBlock().getType().isSolid()) return null;
        run.reach(run.checkpoint() + 1);
        if (run.finished()) {
            quit(player);
            long elapsed = Math.max(1, run.elapsed(System.nanoTime()).toMillis());
            Long best = best(player);
            boolean record = best == null || best > elapsed;
            if (record) {
                cacheBest(player, elapsed);
                plugin.preferences.saveRecord(player, elapsed);
            }
            reportFinish(player, elapsed);
            plugin.ui.say(player, record ? "parkour.record" : "parkour.finished", "time", format(elapsed));
            plugin.ui.sound(player, "success");
        } else {
            plugin.ui.say(player, "parkour.checkpoint", "index", Integer.toString(run.checkpoint()));
        }
        return null;
    }

    private void reportFinish(Player player, long elapsed) {
        if (progression == null) return;
        Instant now = Instant.now();
        var request = RecordParkourTimeRequest.newBuilder().setCourseId(courseId).setElapsedMs(elapsed)
            .setPlayer(PlayerRef.newBuilder().setUuid(LobbyPlayers.id(player)).setName(player.getName()))
            .setFinishedAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
            .build();
        progression.call("ProgressionService", "RecordParkourTime", request, RecordParkourTimeResponse.parser(), true)
            .exceptionally(error -> {
                plugin.getLogger().log(Level.FINE, "Could not report parkour finish for course " + request.getCourseId(), error);
                return null;
            });
    }

    String courseId() { return courseId; }

    @Override
    public void close() {
        stop();
        if (progression != null) progression.close();
    }

    void cacheBest(Player player, long time) {
        if (bestKey != null) player.getPersistentDataContainer().set(bestKey, PersistentDataType.LONG, time);
    }

    Long best(Player player) {
        return bestKey == null ? null : player.getPersistentDataContainer().get(bestKey, PersistentDataType.LONG);
    }

    static String format(long milliseconds) {
        return String.format(Locale.ROOT, "%d.%03d", milliseconds / 1000, milliseconds % 1000);
    }

    void quit(Player player) {
        runs.remove(player.getUniqueId());
        starting.remove(player.getUniqueId());
        recoveries.remove(player.getUniqueId());
    }

    void stop() {
        runs.clear();
        starting.clear();
        recoveries.clear();
        bestKey = null;
        courseId = null;
        course = List.of();
        var iterator = placed.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Location at = entry.getKey();
            if (!at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) continue;
            Block block = at.getBlock();
            if (block.getType() == entry.getValue()) block.setType(Material.AIR, false);
            iterator.remove();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void teleported(PlayerTeleportEvent event) {
        // The parkour start only records a run after its own teleport completes.
        UUID player = event.getPlayer().getUniqueId();
        Location destination = recoveries.remove(player);
        if (destination == null || !destination.equals(event.getTo())) runs.remove(player);
    }
}
