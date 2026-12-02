package us.jcedeno.nexus.survival;

import io.papermc.paper.event.player.PlayerSignCommandPreprocessEvent;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

final class HostedSignCommands implements Listener {
    // Sign commands run with elevated vanilla permissions. Limit opt-ins to
    // exact, read-only commands and dispatch them in the vanilla namespace.
    private static final Set<String> SAFE = Set.of("list", "time query day", "time query daytime", "time query gametime");
    private final Set<String> enabled;

    HostedSignCommands(Collection<String> configured) {
        enabled = configured.stream().filter(SAFE::contains).collect(Collectors.toUnmodifiableSet());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    void signCommand(PlayerSignCommandPreprocessEvent event) {
        String command = event.getMessage();
        if (command.startsWith("/")) command = command.substring(1);
        if (command.startsWith("minecraft:")) command = command.substring("minecraft:".length());
        if (enabled.contains(command)) {
            event.setMessage("/minecraft:" + command);
        } else {
            event.setCancelled(true);
        }
    }
}
