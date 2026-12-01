package us.jcedeno.nexus.uhc.world;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.world.ScatterGeometry.Point;

/** Plans an initial team scatter, then teleports players with bounded work each tick. */
public final class ScatterBatch {
    private final World world;
    private final UhcSettings rules;
    private final Queue<List<UUID>> unplanned;
    private final Map<UUID, Location> placements = new LinkedHashMap<>();
    private final Queue<UUID> pendingTeleports = new ArrayDeque<>();
    private final Map<UUID, CompletableFuture<Boolean>> teleports = new LinkedHashMap<>();
    private final List<Point> reserved = new ArrayList<>();
    private final int total;
    private ScatterSearch search;
    private int completed;

    /** Groups the admitted roster by team and snapshots their order. */
    public ScatterBatch(World world, UhcSettings rules, List<Participant> players) {
        this.world = world;
        this.rules = rules;
        var groups = new LinkedHashMap<String, List<UUID>>();
        for (Participant player : players) {
            String side = player.team().map(team -> team.id()).orElse(player.uuid().toString());
            groups.computeIfAbsent(side, ignored -> new ArrayList<>()).add(player.uuid());
        }
        unplanned = new ArrayDeque<>(groups.values());
        total = players.size();
    }

    /** Advances placement and teleportation. Throws if an initial player cannot be safely placed. */
    public boolean tick() {
        if (!unplanned.isEmpty()) {
            planTeam();
            return false;
        }
        for (var iterator = teleports.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            if (entry.getValue().isDone()) {
                Player player = Bukkit.getPlayer(entry.getKey());
                if (!entry.getValue().join() && player != null && player.isOnline()) {
                    throw new IllegalStateException("Teleport was rejected for " + player.getName());
                }
                iterator.remove();
                completed++;
            }
        }
        int budget = budget(rules.number(SCATTER_RATE), Bukkit.getAverageTickTime(), rules.number(PREGEN_MSPT));
        while (budget-- > 0 && !pendingTeleports.isEmpty() && teleports.size() < rules.number(SCATTER_RATE) * 4) {
            UUID id = pendingTeleports.remove();
            Player player = Bukkit.getPlayer(id);
            if (player == null || !player.isOnline()) {
                completed++;
            } else {
                teleports.put(id, player.teleportAsync(placements.get(id)));
            }
        }
        return pendingTeleports.isEmpty() && teleports.isEmpty();
    }

    /**
     * Teleports allowed this tick. Each one loads the chunks around a new position, so the rate halves when the
     * server nears the pregeneration MSPT limit and drops to one above it. Scatter always keeps moving.
     */
    public static int budget(int perTick, double mspt, int msptLimit) {
        if (mspt >= msptLimit) return 1;
        return mspt >= msptLimit * 0.8 ? Math.max(1, perTick / 2) : perTick;
    }

    private void planTeam() {
        List<UUID> team = unplanned.element();
        if (search == null) {
            search = new ScatterSearch(world, team.size(), rules.number(SCATTER_DISTANCE),
                    rules.number(SCATTER_ATTEMPTS), reserved);
        }
        List<Location> found = search.tick();
        if (found == null) return;
        if (found.isEmpty()) {
            throw new IllegalStateException("Could not find safe scatter positions with the configured team separation");
        }
        for (int i = 0; i < team.size(); i++) {
            UUID player = team.get(i);
            Location position = found.get(i);
            placements.put(player, position);
            pendingTeleports.add(player);
            reserved.add(new Point(position.getBlockX(), position.getBlockZ()));
        }
        unplanned.remove();
        search = null;
    }

    /** Number of outstanding teleports and terrain searches. */
    public int inFlight() { return teleports.size() + (search == null || search.idle() ? 0 : 1); }

    /** Overall scatter progress, including terrain search and teleports. */
    public double progress() { return total == 0 ? 1 : (placements.size() + completed) / (2.0 * total); }

    /** Initial placement of the participant, if planning has reached their team. */
    public Location location(UUID player) {
        Location location = placements.get(player);
        return location == null ? null : location.clone();
    }

    /** Returns true after all in-flight work ends, so a cancelled match can unload safely. */
    public boolean idle() {
        return (search == null || search.idle()) && teleports.values().stream().allMatch(CompletableFuture::isDone);
    }
}
