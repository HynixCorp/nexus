package us.jcedeno.nexus.core;

import org.bukkit.plugin.java.JavaPlugin;

/** Plugin main. Wires services and registers {@link NexusApi} in the ServicesManager. */
public final class NexusCorePlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        // TODO(paper-core): build services, register NexusApi with ServicePriority.Normal, start heartbeat.
    }

    @Override
    public void onDisable() {
        // TODO(paper-core): flush status, close clients.
    }
}
