package us.jcedeno.nexus.game.spectator;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Spectator gamemode plus plugin-scoped visibility, restored on departure. */
public final class DefaultSpectatorService implements SpectatorService {
    // Async chat reads membership; visibility and game mode changes stay on the server thread.
    private final Map<UUID, GameMode> previous = new java.util.concurrent.ConcurrentHashMap<>();
    private final Plugin plugin;
    public DefaultSpectatorService(Plugin plugin) { this.plugin = plugin; }

    public void makeSpectator(Player player) {
        previous.putIfAbsent(player.getUniqueId(), player.getGameMode());
        player.setGameMode(GameMode.SPECTATOR);
        Bukkit.getOnlinePlayers().forEach(viewer -> sync(viewer, player));
        syncViewer(player);
    }

    public boolean isSpectator(Player player) { return previous.containsKey(player.getUniqueId()); }

    public void remove(Player player) {
        GameMode saved = previous.remove(player.getUniqueId());
        if (saved != null) {
            player.setGameMode(saved);
            Bukkit.getOnlinePlayers().forEach(viewer -> viewer.showPlayer(plugin, player));
        }
        syncViewer(player);
    }

    public void syncViewer(Player viewer) {
        for (UUID id : previous.keySet()) {
            Player target = Bukkit.getPlayer(id);
            if (target != null) sync(viewer, target);
        }
    }

    private void sync(Player viewer, Player target) {
        if (viewer.equals(target)) return;
        if (isSpectator(viewer)) viewer.showPlayer(plugin, target);
        else viewer.hidePlayer(plugin, target);
    }
}
