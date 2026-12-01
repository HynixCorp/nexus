package us.jcedeno.nexus.proxy;

import com.google.protobuf.Timestamp;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Punishment;
import static org.assertj.core.api.Assertions.*;
import static us.jcedeno.nexus.proto.v1.PunishmentKind.*;

class BanChecksTest {
    private static final Instant NOW = Instant.parse("2026-01-02T03:00:00Z");
    private static final UUID PLAYER = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @Test void selectsMatchingScopeAndIgnoresExpiredRevokedAndNonBanRecords() {
        var scoped = Punishment.newBuilder().setId("scoped").setKind(PUNISHMENT_KIND_BAN).setServerId("uhc").build();
        var temporary = scoped.toBuilder().setId("temp").clearServerId().setKind(PUNISHMENT_KIND_TEMPBAN)
                .setExpiresAt(timestamp(NOW.plusSeconds(75))).build();
        var expired = temporary.toBuilder().setExpiresAt(timestamp(NOW)).build();
        var revoked = scoped.toBuilder().clearServerId().setRevokedAt(timestamp(NOW)).build();
        var kick = scoped.toBuilder().clearServerId().setKind(PUNISHMENT_KIND_KICK).build();
        var records = List.of(scoped, temporary, expired, revoked, kick);
        assertThat(BanChecks.select(records, "", NOW)).contains(temporary);
        assertThat(BanChecks.select(records, "uhc", NOW)).contains(scoped);
        assertThat(BanChecks.select(records, "lobby", NOW.plusSeconds(80))).isEmpty();
        assertThat(BanChecks.remaining(temporary, NOW)).isEqualTo("1m 15s");
    }

    @Test void coalescesLookupsAndRefreshesAfterTtlOrEvent() {
        var calls = new AtomicInteger();
        var ticker = new AtomicLong();
        var checks = new BanChecks(Duration.ofSeconds(5), ticker::get, Clock.fixed(NOW, ZoneOffset.UTC), key -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(List.of());
        });
        var key = new BanChecks.Key(PLAYER, "");
        assertThat(checks.check(key, "").join()).isEmpty();
        assertThat(checks.check(key, "uhc").join()).isEmpty();
        assertThat(calls).hasValue(1);
        ticker.addAndGet(Duration.ofSeconds(6).toNanos());
        checks.check(key, "").join();
        checks.invalidate(PLAYER.toString(), false);
        checks.check(key, "").join();
        assertThat(calls).hasValue(3);
    }

    @Test void discardsAnInflightSnapshotAfterAnEventEvenIfAnotherLookupStarted() {
        var calls = new AtomicInteger();
        var stale = new CompletableFuture<List<Punishment>>();
        var permanent = Punishment.newBuilder().setId("new-ban").setKind(PUNISHMENT_KIND_BAN).build();
        var checks = new BanChecks(Duration.ofSeconds(5), System::nanoTime, Clock.fixed(NOW, ZoneOffset.UTC), key ->
                calls.incrementAndGet() == 1 ? stale : CompletableFuture.completedFuture(List.of(permanent)));
        var key = new BanChecks.Key(PLAYER, "");
        var first = checks.check(key, "");
        checks.invalidate(PLAYER.toString(), false);
        assertThat(checks.check(key, "").join()).contains(permanent);
        stale.complete(List.of());
        assertThat(first.join()).contains(permanent);
        assertThat(calls).hasValue(2);
    }

    @Test void hashesCanonicalBinaryAddressesUsingTheNetworkKey() throws Exception {
        var ipv4 = InetAddress.getByName("192.0.2.1");
        byte[] mapped = new byte[16];
        mapped[10] = (byte) 255;
        mapped[11] = (byte) 255;
        System.arraycopy(ipv4.getAddress(), 0, mapped, 12, 4);
        byte[] key = new byte[32];
        byte[] other = Arrays.copyOf(key, key.length);
        other[0] = 5;
        String hash = BanChecks.addressHash(ipv4, key);
        assertThat(hash).matches("[0-9a-f]{64}")
                .isEqualTo(BanChecks.addressHash(Inet6Address.getByAddress(null, mapped, 0), key))
                .isNotEqualTo(BanChecks.addressHash(ipv4, other));
        assertThat(BanChecks.addressHash(ipv4, new byte[0])).isEmpty();
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.newBuilder().setSeconds(value.getEpochSecond()).setNanos(value.getNano()).build();
    }
}
