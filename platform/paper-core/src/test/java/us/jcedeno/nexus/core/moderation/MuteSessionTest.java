package us.jcedeno.nexus.core.moderation;

import com.google.protobuf.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Punishment;
import static org.assertj.core.api.Assertions.*;
import static us.jcedeno.nexus.proto.v1.PunishmentKind.*;

class MuteSessionTest {
    private final MutableClock clock = new MutableClock();

    @Test void filtersScopeAndAppliesExpiryWithoutWaitingForRefresh() {
        var session = new MuteSession(clock, "lobby", Duration.ofSeconds(5));
        var temporary = mute("temp").toBuilder().setKind(PUNISHMENT_KIND_TEMPMUTE)
            .setExpiresAt(timestamp(clock.instant().plusSeconds(2))).build();
        var remote = mute("remote").toBuilder().setServerId("uhc").build();
        var ban = mute("ban").toBuilder().setKind(PUNISHMENT_KIND_BAN).build();
        session.refresh(() -> CompletableFuture.completedFuture(List.of(temporary, remote, ban)));
        assertThat(session.decision(true)).isEqualTo(new MuteSession.Decision(MuteSession.State.MUTED, temporary));
        clock.advance(2);
        assertThat(session.decision(true).state()).isEqualTo(MuteSession.State.ALLOWED);
    }

    @Test void eventsTakeEffectImmediatelyAndFenceStaleSnapshots() {
        var session = new MuteSession(clock, "lobby", Duration.ofSeconds(5));
        var stale = new CompletableFuture<List<Punishment>>();
        session.refresh(() -> stale);
        assertThat(session.decision(false).state()).isEqualTo(MuteSession.State.LOADING);
        var networkMute = mute("network");
        assertThat(session.update(networkMute)).isTrue();
        assertThat(session.decision(false).state()).isEqualTo(MuteSession.State.MUTED);
        stale.complete(List.of());
        assertThat(session.decision(false).state()).isEqualTo(MuteSession.State.MUTED);
        session.refresh(() -> CompletableFuture.completedFuture(List.of(networkMute)));
        session.update(networkMute.toBuilder().setRevokedAt(timestamp(clock.instant())).build());
        session.refresh(() -> CompletableFuture.completedFuture(List.of()));
        assertThat(session.decision(true).state()).isEqualTo(MuteSession.State.ALLOWED);
    }

    @Test void outagePolicyPreservesKnownMutesAndSupportsFailOpenOrClosed() {
        var session = new MuteSession(clock, "lobby", Duration.ofSeconds(5));
        session.refresh(() -> CompletableFuture.failedFuture(new IllegalStateException("offline")));
        assertThat(session.decision(false).state()).isEqualTo(MuteSession.State.ALLOWED);
        assertThat(session.decision(true).state()).isEqualTo(MuteSession.State.UNAVAILABLE);
        var permanent = mute("network");
        session.update(permanent);
        session.refresh(() -> CompletableFuture.failedFuture(new IllegalStateException("offline")));
        assertThat(session.decision(false).state()).isEqualTo(MuteSession.State.MUTED);
    }

    private static Punishment mute(String id) {
        return Punishment.newBuilder().setId(id).setKind(PUNISHMENT_KIND_MUTE).build();
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.newBuilder().setSeconds(value.getEpochSecond()).setNanos(value.getNano()).build();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-02T03:00:00Z");
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
