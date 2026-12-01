package us.jcedeno.nexus.game.world;

import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.event.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;

/** Resolves pending caller futures when Paper cancels all of a disabled plugin's scheduled work. */
final class WorldTasks {
    private WorldTasks() {}

    static <T> CompletableFuture<T> future(Plugin plugin) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Listener lifetime = new Listener() {
            @EventHandler public void onDisable(PluginDisableEvent event) {
                if (event.getPlugin() == plugin) result.cancel(false);
            }
        };
        Bukkit.getPluginManager().registerEvents(lifetime, plugin);
        result.whenComplete((value, error) -> HandlerList.unregisterAll(lifetime));
        return result;
    }
}
