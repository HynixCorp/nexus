package us.jcedeno.nexus.core.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SchedulersTest {
    private final Server server = mock(Server.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);
    private final Plugin core = plugin();
    private final Plugin game = plugin();
    private Schedulers.Lifecycle lifecycle;
    private Consumer<ScheduledTask> checkCancelled;

    @BeforeEach
    void installTracker() {
        var manager = mock(PluginManager.class);
        var globalScheduler = mock(GlobalRegionScheduler.class);
        when(server.getPluginManager()).thenReturn(manager);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getGlobalRegionScheduler()).thenReturn(globalScheduler);
        when(globalScheduler.runAtFixedRate(eq(core), any(), eq(1L), eq(1L))).thenAnswer(call -> {
            checkCancelled = call.getArgument(1);
            return null;
        });
        Schedulers.initialize(core);
        var listener = ArgumentCaptor.forClass(Listener.class);
        verify(manager).registerEvents(listener.capture(), eq(core));
        lifecycle = (Schedulers.Lifecycle) listener.getValue();
    }

    @AfterEach
    void shutDownTracker() {
        disable(core);
    }

    @Test
    void completesExceptionallyWhenBukkitCancelsQueuedTasks() {
        var syncTask = mock(BukkitTask.class);
        var asyncTask = mock(BukkitTask.class);
        when(scheduler.runTask(eq(game), any(Runnable.class))).thenReturn(syncTask);
        when(scheduler.runTaskAsynchronously(eq(game), any(Runnable.class))).thenReturn(asyncTask);

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            var sync = Schedulers.sync(game, () -> {});
            var async = Schedulers.async(game, () -> 42);
            assertThat(sync).isNotDone();
            assertThat(async).isNotDone();

            when(syncTask.isCancelled()).thenReturn(true);
            when(asyncTask.isCancelled()).thenReturn(true);
            checkCancelled.accept(null);

            assertThatThrownBy(sync::join).isInstanceOf(CancellationException.class);
            assertThatThrownBy(async::join).isInstanceOf(CancellationException.class);
        }
    }

    @Test
    void disablingAPluginCancelsOnlyItsWorkIncludingCallbacksThatHaveNotBeenScheduled() {
        var upstream = new CompletableFuture<String>();
        var called = new AtomicBoolean();
        var queued = Schedulers.async(game, () -> 42);
        var callback = Schedulers.onMain(game, upstream, (value, failure) -> called.set(true));
        var other = Schedulers.async(core, () -> 42);

        disable(game);

        assertThatThrownBy(queued::join).isInstanceOf(CancellationException.class);
        assertThatThrownBy(callback::join).isInstanceOf(CancellationException.class);
        assertThat(upstream).isNotDone();
        assertThat(other).isNotDone();
        upstream.complete("late");
        assertThat(called).isFalse();
    }

    @Test
    void rejectsWorkSubmittedAfterDisable() {
        when(game.isEnabled()).thenReturn(false);
        var called = new AtomicBoolean();
        assertThatThrownBy(Schedulers.sync(game, () -> called.set(true))::join).isInstanceOf(CancellationException.class);
        assertThat(called).isFalse();
    }

    private Plugin plugin() {
        var plugin = mock(Plugin.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        return plugin;
    }

    private void disable(Plugin plugin) {
        var event = mock(PluginDisableEvent.class);
        when(event.getPlugin()).thenReturn(plugin);
        lifecycle.onDisable(event);
    }
}
