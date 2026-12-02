package us.jcedeno.nexus.core.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.event.server.PluginDisableEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.SessionResult;
import us.jcedeno.nexus.testing.PaperExtension;

class SessionReporterTest {
    @RegisterExtension
    final PaperExtension paper = new PaperExtension();

    @Test
    void freezesCompletedWindowsAndRetriesWithoutCountingNewEventsInTheRetry() {
        var clock = new TestClock();
        var sent = new ArrayList<SessionResult>();
        var firstReply = new CompletableFuture<Void>();
        UUID player = UUID.randomUUID();
        paper.enable(plugin -> {
            var reporter = new SessionReporter(plugin, result -> {
                sent.add(result);
                return sent.size() == 1 ? firstReply : CompletableFuture.completedFuture(null);
            }, clock, true);
            reporter.add(player, "kills", 1);
            reporter.add(player, "kills", 2);
            reporter.add(player, "blocks", Long.MAX_VALUE);
            reporter.add(player, "coins", 63);
            reporter.add(player, "wins", 63);
            reporter.add(player, "visits", 64);
            reporter.add(player, "dropped", 1);
            advance(clock, 60);
            reporter.add(player, "kills", 8);
        });
        assertThat(sent).isEmpty();
        advance(clock, 5);
        assertThat(sent).hasSize(1);
        var first = sent.getFirst();
        assertThat(first.getWindowStart().getSeconds()).isEqualTo(TestClock.START.getEpochSecond());
        assertThat(first.getStatsOrThrow(player.toString()).getDeltasMap())
            .containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                "kills", 3L, "blocks", 64L, "coins", 63L, "wins", 63L, "visits", 63L));

        firstReply.completeExceptionally(new NexusRpcException("unavailable", "proxy resync"));
        advance(clock, 1);
        assertThat(sent).hasSize(1);
        advance(clock, 1);
        assertThat(sent).containsExactly(first, first);

        advance(clock, 58);
        assertThat(sent).hasSize(3);
        var second = sent.getLast();
        assertThat(second.getWindowStart().getSeconds()).isEqualTo(TestClock.START.plusSeconds(60).getEpochSecond());
        assertThat(second.getStatsOrThrow(player.toString()).getDeltasMap()).containsExactlyEntriesOf(java.util.Map.of("kills", 8L));
        advance(clock, 60);
        assertThat(sent).hasSize(3);
    }

    @Test
    void skipsStandaloneAndDoesNotRetryPermanentRejection() {
        var clock = new TestClock();
        List<SessionResult> sent = new ArrayList<>();
        paper.enable(plugin -> {
            var standalone = new SessionReporter(plugin, result -> {
                throw new AssertionError("Standalone reporter made an RPC");
            }, clock, false);
            var managed = new SessionReporter(plugin, result -> {
                sent.add(result);
                return CompletableFuture.failedFuture(new NexusRpcException("permission_denied", "disabled template"));
            }, clock, true);
            var player = UUID.randomUUID();
            standalone.add(player, "wins", 1);
            managed.add(player, "wins", 1);
        });
        advance(clock, 65);
        advance(clock, 10);
        advance(clock, 30);
        assertThat(sent).hasSize(1);
    }

    @TempDir Path data;

    @Test
    void replaysPartialAndUnacknowledgedWindowsAndPreservesIdempotencyKeys() throws Exception {
        var clock = new TestClock();
        var player = UUID.randomUUID();
        var plugin = MockBukkit.createMockPlugin("original");
        Path file = data.resolve("session-results.bin");
        var outbox = new SessionJournal(file, Runnable::run);
        var original = new ArrayList<SessionResult>();
        var reporter = new SessionReporter(plugin, result -> {
            original.add(result);
            return new CompletableFuture<>();
        }, clock, true, outbox);
        reporter.add(player, "kills", 60);
        advance(clock, 1);
        Path snapshot = Files.copy(file, Files.createDirectory(data.resolve("restored")).resolve("session-results.bin"));

        paper.server().getPluginManager().disablePlugin(plugin);
        var restored = MockBukkit.createMockPlugin("restored");
        var replayed = new ArrayList<SessionResult>();
        // A lost acknowledgment simulates a report already committed by the server.
        var unacknowledged = new SessionReporter(restored, result -> {
            original.add(result);
            return new CompletableFuture<>();
        }, clock, true, new SessionJournal(snapshot, Runnable::run));
        unacknowledged.add(player, "kills", 9);
        advance(clock, 64);
        advance(clock, 1);
        advance(clock, 1);
        assertThat(original).hasSize(1);
        var first = original.getFirst();
        assertThat(first.getWindowStart().getSeconds()).isEqualTo(TestClock.START.getEpochSecond());
        assertThat(first.getStatsOrThrow(player.toString()).getDeltasOrThrow("kills")).isEqualTo(64);

        Path crashCopy = Files.copy(snapshot, Files.createDirectory(data.resolve("crashed")).resolve("session-results.bin"));
        paper.server().getPluginManager().disablePlugin(restored);
        var restarted = MockBukkit.createMockPlugin("restarted");
        new SessionReporter(restarted, result -> {
            replayed.add(result);
            return CompletableFuture.completedFuture(null);
        }, clock, true, new SessionJournal(crashCopy, Runnable::run));
        advance(clock, 1);
        advance(clock, 1);
        advance(clock, 1);
        assertThat(replayed).containsExactly(first);
        assertThat(new SessionJournal(crashCopy, Runnable::run).load().join()).isEmpty();
    }

    @Test
    void replayDropsExpiredAndConflictingWindowsFromDisk() {
        var clock = new TestClock();
        var plugin = MockBukkit.createMockPlugin("rejected");
        var outbox = new SessionJournal(data.resolve("session-results.bin"), Runnable::run);
        var windows = new ArrayList<SessionResult>();
        for (int minutes : List.of(2, 1)) {
            windows.add(SessionResult.newBuilder()
                .setWindowStart(com.google.protobuf.Timestamp.newBuilder().setSeconds(TestClock.START.minusSeconds(60L * minutes).getEpochSecond()))
                .putStats(UUID.randomUUID().toString(), us.jcedeno.nexus.proto.v1.StatDeltas.newBuilder().putDeltas("wins", 1).build())
                .build());
        }
        outbox.write(windows).join();
        var sent = new ArrayList<SessionResult>();
        new SessionReporter(plugin, result -> {
            sent.add(result);
            String code = sent.size() == 1 ? "invalid_argument" : "already_exists";
            return CompletableFuture.failedFuture(new java.util.concurrent.CompletionException(
                new java.util.concurrent.CompletionException(new NexusRpcException(code, "rejected window"))));
        }, clock, true, outbox);
        advance(clock, 6);
        for (int tick = 0; tick < 7; tick++) advance(clock, 1);
        assertThat(sent).containsExactlyElementsOf(windows);
        assertThat(outbox.load().join()).isEmpty();
    }

    @Test
    void disableFlushesTheCurrentWindowBeforeTheFirstScheduledCheckpoint() {
        var clock = new TestClock();
        var plugin = MockBukkit.createMockPlugin("shutdown");
        var player = UUID.randomUUID();
        var outbox = new SessionJournal(data.resolve("session-results.bin"), Runnable::run);
        var reporter = new SessionReporter(plugin, ignored -> new CompletableFuture<>(), clock, true, outbox);
        reporter.add(player, "wins", 2);
        // Real Paper fires this event before disabling the plugin.
        paper.server().getPluginManager().callEvent(new PluginDisableEvent(plugin));
        assertThat(outbox.load().join()).singleElement().satisfies(result ->
            assertThat(result.getStatsOrThrow(player.toString()).getDeltasOrThrow("wins")).isEqualTo(2));
    }

    private void advance(TestClock clock, int seconds) {
        clock.instant = clock.instant.plusSeconds(seconds);
        paper.server().getScheduler().performTicks(20);
    }

    private static final class TestClock extends Clock {
        static final Instant START = Instant.parse("2026-12-02T12:00:00Z");
        private Instant instant = START;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant, zone); }
        @Override public Instant instant() { return instant; }
    }
}
