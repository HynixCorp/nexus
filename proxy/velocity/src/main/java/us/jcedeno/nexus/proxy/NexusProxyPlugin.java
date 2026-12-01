package us.jcedeno.nexus.proxy;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

@Plugin(id = "nexus-proxy", name = "NexusProxy", version = "0.1.0", authors = {"jcedeno"},
        description = "Dynamic server registry, hostname routing, wake-on-join and matchmaking for Nexus")
public final class NexusProxyPlugin {
    private final ProxyServer proxy;
    private final Logger logger;

    @Inject
    public NexusProxyPlugin(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent event) {
        logger.info("NexusProxy starting on {}", proxy.getVersion().getVersion());
        // TODO(proxy): registry sync, host routing, wake-on-join, assignments, commands.
    }
}
