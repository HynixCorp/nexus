package us.jcedeno.nexus.uhc.combat;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/** Tracks freshly mined ore and flags high diamond discovery rates for staff. */
public final class OreAlerts implements Listener {
    private final UhcMatch match;
    private final Map<UUID, ArrayDeque<Long>> diamonds = new HashMap<>();
    private final Set<UUID> muted = new HashSet<>();
    private final Set<Location> placed = new HashSet<>();

    /** Binds alerts to the match and its configurable observation window. */
    public OreAlerts(UhcMatch match) { this.match = match; }

    /** Toggles ore alerts for one staff member and returns the new state. */
    public boolean toggle(Player player) {
        UUID id = player.getUniqueId();
        if (muted.remove(id)) return true;
        muted.add(id);
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (match.playing(event.getPlayer()) && ore(event.getBlockPlaced().getType()) != null) {
            placed.add(event.getBlockPlaced().getLocation());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlock();
        String ore = ore(block.getType());
        if (ore == null || !match.playing(player) || placed.remove(block.getLocation())) return;
        match.session().stat(player.getUniqueId(), ore.equals("diamond") ? "diamonds" : "gold", 1);
        String coords = block.getX() + ", " + block.getY() + ", " + block.getZ();
        send("ore.mined", "player", player.getName(), "ore", ore, "coords", coords);
        if (ore.equals("diamond")) {
            match.session().stat(player.getUniqueId(), "diamonds_mined", 1);
            long now = match.elapsedSeconds();
            int window = match.rules().number(ORE_WINDOW);
            int threshold = match.rules().number(ORE_ALERT);
            var recent = diamonds.computeIfAbsent(player.getUniqueId(), ignored -> new ArrayDeque<>());
            while (!recent.isEmpty() && now - recent.getFirst() >= window) recent.removeFirst();
            recent.addLast(now);
            if (recent.size() == threshold) {
                send("ore.suspicious", "player", player.getName(), "count", recent.size(), "window", window);
            }
        }
    }

    private void send(String key, Object... placeholders) {
        Bukkit.getOnlinePlayers().stream().filter(match::staff)
                .filter(player -> !match.session().active(player.getUniqueId()) || match.moderator(player))
                .filter(player -> !muted.contains(player.getUniqueId()))
                .forEach(player -> match.text().send(player, key, placeholders));
    }

    private static String ore(Material material) {
        return switch (material) {
            case DIAMOND_ORE, DEEPSLATE_DIAMOND_ORE -> "diamond";
            case GOLD_ORE, DEEPSLATE_GOLD_ORE, NETHER_GOLD_ORE -> "gold";
            default -> null;
        };
    }
}
