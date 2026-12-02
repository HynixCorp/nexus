package us.jcedeno.nexus.core.persistence;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import net.kyori.adventure.text.TranslatableComponent;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/** Runs the Paper side of the local periodic snapshot lease. */
public final class OnlineSnapshots implements AutoCloseable {
    private static final Duration PLUGINS = Duration.ofSeconds(5);
    private static final Duration WATCHDOG = Duration.ofSeconds(16);
    private static final Duration REQUEST = Duration.ofSeconds(2);

    private final Plugin plugin;
    private final URI endpoint;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(REQUEST).build();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ScheduledTask poller;

    /** Polls the agent's loopback inbox while this plugin is enabled. */
    public OnlineSnapshots(Plugin plugin, URI endpoint) {
        this.plugin = plugin;
        this.endpoint = endpoint;
        poller = plugin.getServer().getAsyncScheduler().runAtFixedRate(plugin, ignored -> poll(), 1, 1, TimeUnit.SECONDS);
    }

    private void poll() {
        if (!busy.compareAndSet(false, true)) return;
        http.sendAsync(HttpRequest.newBuilder(endpoint).timeout(REQUEST).GET().build(), HttpResponse.BodyHandlers.ofString())
            .whenComplete((response, error) -> {
                if (error != null || response.statusCode() != 200 || !plugin.isEnabled()) {
                    busy.set(false);
                    return;
                }
                try {
                    String id = UUID.fromString(response.body()).toString();
                    plugin.getServer().getScheduler().runTask(plugin, () -> handle(id));
                } catch (RuntimeException failure) {
                    busy.set(false);
                    plugin.getLogger().log(Level.FINE, "Could not schedule snapshot preparation", failure);
                }
            });
    }

    private void handle(String id) {
        var server = plugin.getServer();
        Runnable frozen = () -> {
            if (!server.dispatchCommand(server.getConsoleSender(), "minecraft:save-off")
                || server.getWorlds().stream().anyMatch(World::isAutoSave)) {
                throw new IllegalStateException("Paper did not disable world saving");
            }
            var saved = new AtomicBoolean();
            var feedback = server.createCommandSender(message -> {
                if (message instanceof TranslatableComponent text && text.key().equals("commands.save.success")) {
                    saved.set(true);
                }
            });
            if (!server.dispatchCommand(feedback, "minecraft:save-all flush") || !saved.get()) {
                throw new IllegalStateException("Paper did not confirm save-all flush");
            }
        };
        Runnable resume = () -> {
            try {
                server.dispatchCommand(server.getConsoleSender(), "minecraft:save-on");
            } finally {
                // Restore the flags even if a command fails.
                server.getWorlds().forEach(world -> world.setAutoSave(true));
            }
        };
        try {
            capture(plugin, frozen, resume, () -> post(id, "prepared", WATCHDOG), PLUGINS, WATCHDOG);
            finish(id, "released");
        } catch (Exception failure) {
            plugin.getLogger().log(Level.WARNING, "Online snapshot canceled; Paper saving resumed", failure);
            finish(id, "aborted");
        }
    }

    // Keep this barrier in one server turn. Letting another tick run permits explicit player
    // saves, chunk unloads and game writes even with autosave disabled.
    static void capture(Plugin plugin, Runnable freeze, Runnable resume,
                        Supplier<CompletableFuture<Boolean>> capture,
                        Duration plugins, Duration watchdog) throws Exception {
        try {
            freeze.run();
            long started = System.nanoTime();
            var event = new SnapshotPrepareEvent();
            plugin.getServer().getPluginManager().callEvent(event);
            var checkpoints = event.completion();
            long remaining = plugins.toNanos() - (System.nanoTime() - started);
            if (remaining <= 0) throw new TimeoutException("Snapshot preparation exceeded the plugin deadline");
            checkpoints.get(remaining, TimeUnit.NANOSECONDS);
            if (!capture.get().get(watchdog.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("Agent canceled snapshot capture");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            resume.run();
        }
    }

    private CompletableFuture<Boolean> post(String id, String phase, Duration timeout) {
        return http.sendAsync(HttpRequest.newBuilder(URI.create(endpoint + "/" + id + "/" + phase))
                .timeout(timeout).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
            .thenApply(response -> response.statusCode() == 204);
    }

    private void finish(String id, String phase) {
        post(id, phase, REQUEST).whenComplete((response, failure) -> busy.set(false));
    }

    /** Stops accepting snapshot work during NexusCore disable. */
    @Override public void close() {
        poller.cancel();
        http.shutdownNow();
    }
}
