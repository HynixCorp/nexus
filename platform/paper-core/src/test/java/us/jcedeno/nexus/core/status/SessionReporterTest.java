package us.jcedeno.nexus.core.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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
