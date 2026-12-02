package us.jcedeno.nexus.core.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;

class OnlineSnapshotsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test
    void firesSynchronousBarrierBeforeAcknowledgingAndResumesSaving() throws Exception {
        var calls = new ArrayList<String>();
        Plugin plugin = install(calls, CompletableFuture.completedFuture(null));
        OnlineSnapshots.capture(plugin, () -> calls.add("save-off; save-all flush"), () -> calls.add("save-on"), () -> {
            calls.add("captured");
            return CompletableFuture.completedFuture(true);
        }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertThat(calls).containsExactly("save-off; save-all flush", "plugin flush", "captured", "save-on");
    }

    @Test
    void pluginDeadlineRejectsCaptureAndRestoresSaving() {
        var calls = new ArrayList<String>();
        Plugin plugin = install(calls, new CompletableFuture<>());
        assertThatThrownBy(() -> OnlineSnapshots.capture(plugin, () -> calls.add("save-off"), () -> calls.add("save-on"),
            () -> { throw new AssertionError("Timed-out plugin was acknowledged"); }, Duration.ofMillis(20), Duration.ofSeconds(1)))
            .isInstanceOf(TimeoutException.class);
        assertThat(calls).containsExactly("save-off", "plugin flush", "save-on");
    }

    @Test
    void watchdogRestoresSavingWhenAgentDisappears() {
        var calls = new ArrayList<String>();
        Plugin plugin = install(calls, CompletableFuture.completedFuture(null));
        assertThatThrownBy(() -> OnlineSnapshots.capture(plugin, () -> calls.add("save-off"), () -> calls.add("save-on"),
            CompletableFuture::new, Duration.ofSeconds(1), Duration.ofMillis(20))).isInstanceOf(TimeoutException.class);
        assertThat(calls).containsExactly("save-off", "plugin flush", "save-on");
    }

    private Plugin install(List<String> calls, CompletableFuture<Void> checkpoint) {
        var enabled = new AtomicReference<Plugin>();
        paper.enable(plugin -> {
            enabled.set(plugin);
            paper.server().getPluginManager().registerEvents(new Listener() {
                @EventHandler public void prepare(SnapshotPrepareEvent event) {
                    assertThat(event.isAsynchronous()).isFalse();
                    event.flush(() -> {
                        calls.add("plugin flush");
                        return checkpoint;
                    });
                }
            }, plugin);
        });
        return enabled.get();
    }
}
