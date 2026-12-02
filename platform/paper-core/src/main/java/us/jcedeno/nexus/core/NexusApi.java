package us.jcedeno.nexus.core;

import org.bukkit.Bukkit;
import us.jcedeno.nexus.core.gui.Dialogs;
import us.jcedeno.nexus.core.gui.MenuService;
import us.jcedeno.nexus.core.sidebar.SidebarService;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.core.status.ServerStatus;
import us.jcedeno.nexus.core.text.Messages;

/**
 * Entry point for every plugin running on a Nexus Paper server.
 *
 * <p>Obtain it with {@link #get()} after NexusCore has enabled (declare a {@code server} dependency on
 * {@code NexusCore} with {@code load: BEFORE} in your paper-plugin.yml).
 */
public interface NexusApi {

    /** Identity/settings of this server as provided by the platform (or dev defaults in standalone mode). */
    ServerContext context();

    /** Report live game state / metadata / match results / shutdown requests to the platform. */
    ServerStatus status();

    /** Inventory menu framework (chest GUIs with pagination, async loading, click handling). */
    MenuService menus();

    /** Paper-native text, numeric, choice and confirmation prompts. */
    default Dialogs dialogs() {
        throw new UnsupportedOperationException("Dialogs are unavailable in this NexusApi implementation");
    }

    /** Flicker-free per-player sidebars. */
    SidebarService sidebars();

    /** MiniMessage formatting + translations (lang/*.yml bundles). */
    Messages messages();

    /**
     * Async client for the control plane. Calls succeed only as far as the server's credential permits.
     * Behind the pod agent's loopback relay no token is sent and the agent signs each request
     * ({@link us.jcedeno.nexus.client.ControlPlaneAccess}). Throws {@link IllegalStateException} in standalone mode.
     */
    us.jcedeno.nexus.client.ControlPlaneClient controlPlane();

    /** NATS events (publish/subscribe). Throws {@link IllegalStateException} in standalone mode. */
    us.jcedeno.nexus.client.NexusEvents events();

    /**
     * Cosmetic hooks for game moments (kills, victories, projectiles, cages). Returns
     * {@link us.jcedeno.nexus.core.cosmetics.CosmeticHooks#NONE} when the cosmetics plugin is absent.
     */
    default us.jcedeno.nexus.core.cosmetics.CosmeticHooks cosmetics() {
        return us.jcedeno.nexus.core.cosmetics.CosmeticHooks.get();
    }

    /** True when running without a platform agent (local dev via runServer). */
    boolean standalone();

    static NexusApi get() {
        NexusApi api = Bukkit.getServicesManager().load(NexusApi.class);
        if (api == null) {
            throw new IllegalStateException("NexusCore is not enabled");
        }
        return api;
    }
}
