package us.jcedeno.nexus.core.scheduler;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/** Paper scheduler helpers bound to the calling plugin's lifecycle. */
public final class Schedulers {
    private Schedulers() {}

    /** Runs on the main thread and returns completion, including any exception from the action. */
    public static CompletableFuture<Void> sync(Plugin plugin, Runnable action) {
        return submit(plugin, false, () -> {
            action.run();
            return null;
        });
    }

    /** Runs blocking or CPU-intensive work on Bukkit's asynchronous scheduler. */
    public static <T> CompletableFuture<T> async(Plugin plugin, Supplier<T> action) {
        return submit(plugin, true, action);
    }

    /** Invokes a completion callback on the Paper thread for both success and failure. */
    public static <T> CompletableFuture<Void> onMain(
        Plugin plugin, CompletionStage<T> stage, BiConsumer<? super T, ? super Throwable> callback
    ) {
        return stage.handle((value, failure) -> sync(plugin, () -> callback.accept(value, failure)))
            .thenCompose(completion -> completion).toCompletableFuture();
    }

    private static <T> CompletableFuture<T> submit(Plugin plugin, boolean asynchronous, Supplier<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable task = () -> {
            if (result.isDone()) return;
            try {
                result.complete(action.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        };
        try {
            if (asynchronous) plugin.getServer().getScheduler().runTaskAsynchronously(plugin, task);
            else if (Bukkit.isPrimaryThread()) task.run();
            else plugin.getServer().getScheduler().runTask(plugin, task);
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
        return result;
    }
}
