package us.jcedeno.nexus.core.scheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Paper scheduler helpers bound to the calling plugin's lifecycle. */
public final class Schedulers {
    private static final Map<Plugin, Set<Pending<?>>> PENDING = new HashMap<>();
    private static boolean stopping;

    private Schedulers() {}

    /** Installs the disable listener and task cancellation check when NexusCore enables. */
    public static void initialize(Plugin core) {
        synchronized (PENDING) {
            stopping = false;
        }
        var lifecycle = new Lifecycle(core);
        var server = core.getServer();
        server.getPluginManager().registerEvents(lifecycle, core);
        // Keep the observer running when Bukkit cancels all of NexusCore's legacy tasks.
        server.getGlobalRegionScheduler().runAtFixedRate(core, ignored -> lifecycle.checkCancelled(), 1, 1);
    }

    /** Runs on the main thread and returns completion, including any exception from the action. */
    public static CompletableFuture<Void> sync(Plugin plugin, Runnable action) {
        Pending<Void> pending = track(plugin);
        schedule(plugin, false, pending, () -> {
            action.run();
            return null;
        });
        return pending.result;
    }

    /** Runs blocking or CPU-intensive work on Bukkit's asynchronous scheduler. */
    public static <T> CompletableFuture<T> async(Plugin plugin, Supplier<T> action) {
        Pending<T> pending = track(plugin);
        schedule(plugin, true, pending, action);
        return pending.result;
    }

    /** Invokes a completion callback on the Paper thread for both success and failure. */
    public static <T> CompletableFuture<Void> onMain(
        Plugin plugin, CompletionStage<T> stage, BiConsumer<? super T, ? super Throwable> callback
    ) {
        Pending<Void> pending = track(plugin);
        if (pending.result.isDone()) return pending.result;
        try {
            stage.whenComplete((value, failure) -> schedule(plugin, false, pending, () -> {
                callback.accept(value, failure);
                return null;
            }));
        } catch (RuntimeException e) {
            pending.result.completeExceptionally(e);
        }
        return pending.result;
    }

    private static <T> Pending<T> track(Plugin plugin) {
        var pending = new Pending<T>();
        synchronized (PENDING) {
            if (stopping || !plugin.isEnabled()) {
                pending.cancel();
                return pending;
            }
            PENDING.computeIfAbsent(plugin, ignored -> new HashSet<>()).add(pending);
        }
        pending.result.whenComplete((value, failure) -> {
            synchronized (PENDING) {
                Set<Pending<?>> tasks = PENDING.get(plugin);
                if (tasks != null && tasks.remove(pending) && tasks.isEmpty()) PENDING.remove(plugin);
            }
        });
        return pending;
    }

    private static <T> void schedule(Plugin plugin, boolean asynchronous, Pending<T> pending, Supplier<T> action) {
        if (pending.result.isDone()) return;
        Runnable task = () -> {
            if (pending.result.isDone()) return;
            if (!plugin.isEnabled()) {
                pending.cancel();
                return;
            }
            try {
                pending.result.complete(action.get());
            } catch (Throwable failure) {
                pending.result.completeExceptionally(failure);
            }
        };
        try {
            if (asynchronous) pending.task = plugin.getServer().getScheduler().runTaskAsynchronously(plugin, task);
            else if (Bukkit.isPrimaryThread()) task.run();
            else pending.task = plugin.getServer().getScheduler().runTask(plugin, task);
        } catch (RuntimeException e) {
            if (plugin.isEnabled()) pending.result.completeExceptionally(e);
            else pending.cancel();
        }
    }

    static final class Lifecycle implements Listener {
        private final Plugin core;

        Lifecycle(Plugin core) {
            this.core = core;
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onDisable(PluginDisableEvent event) {
            List<Pending<?>> cancelled = new ArrayList<>();
            synchronized (PENDING) {
                if (event.getPlugin() == core) {
                    stopping = true;
                    PENDING.values().forEach(cancelled::addAll);
                    PENDING.clear();
                } else {
                    Set<Pending<?>> tasks = PENDING.remove(event.getPlugin());
                    if (tasks != null) cancelled.addAll(tasks);
                }
            }
            cancelled.forEach(Pending::cancel);
        }

        // Bukkit exposes cancellation on the task handle but does not emit an event for it.
        void checkCancelled() {
            List<Pending<?>> cancelled = new ArrayList<>();
            synchronized (PENDING) {
                PENDING.forEach((plugin, tasks) -> {
                    for (var pending : tasks) {
                        BukkitTask task = pending.task;
                        if (!plugin.isEnabled() || (task != null && task.isCancelled())) cancelled.add(pending);
                    }
                });
            }
            cancelled.forEach(Pending::cancel);
        }
    }

    private static final class Pending<T> {
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private volatile BukkitTask task;

        private void cancel() {
            result.cancel(false);
        }
    }
}
