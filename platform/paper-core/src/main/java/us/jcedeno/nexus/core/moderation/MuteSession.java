package us.jcedeno.nexus.core.moderation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import us.jcedeno.nexus.proto.v1.Punishment;
import us.jcedeno.nexus.proto.v1.PunishmentKind;

final class MuteSession {
    enum State { ALLOWED, LOADING, UNAVAILABLE, MUTED }

    record Decision(State state, Punishment punishment) {}

    private final Clock clock;
    private final String server;
    private final Duration ttl;
    private final Map<String, Punishment> mutes = new HashMap<>();
    private Instant refreshAfter = Instant.MIN;
    private boolean loading;
    private boolean attempted;
    private boolean healthy;
    private long revision;

    MuteSession(Clock clock, String server, Duration ttl) {
        this.clock = clock;
        this.server = server;
        this.ttl = ttl;
    }

    void refresh(Supplier<CompletableFuture<List<Punishment>>> lookup) {
        long expected;
        synchronized (this) {
            if (loading || clock.instant().isBefore(refreshAfter)) return;
            loading = true;
            expected = revision;
        }

        try {
            lookup.get().whenComplete((result, failure) -> complete(expected, result, failure));
        } catch (RuntimeException failure) {
            complete(expected, null, failure);
        }
    }

    private synchronized void complete(long expected, List<Punishment> result, Throwable failure) {
        loading = false;
        if (revision != expected) return;
        attempted = true;
        healthy = failure == null;
        Instant now = clock.instant();
        refreshAfter = now.plus(ttl);
        if (healthy) {
            mutes.clear();
            for (Punishment punishment : result) {
                if (applies(punishment) && isActive(punishment, now)) mutes.put(punishment.getId(), punishment);
            }
        }
        mutes.values().removeIf(punishment -> !isActive(punishment, now));
    }

    synchronized boolean update(Punishment punishment) {
        if (!applies(punishment)) return false;
        ++revision;
        refreshAfter = Instant.MIN;
        if (isActive(punishment, clock.instant())) mutes.put(punishment.getId(), punishment);
        else mutes.remove(punishment.getId());
        return true;
    }

    synchronized Decision decision(boolean failClosed) {
        Instant now = clock.instant();
        var mute = mutes.values().stream().filter(p -> isActive(p, now))
                .max(Comparator.comparing(MuteSession::expires).thenComparing(Punishment::getId));
        if (mute.isPresent()) return new Decision(State.MUTED, mute.get());
        if (!attempted) return new Decision(State.LOADING, null);
        if ((!healthy || !now.isBefore(refreshAfter.plus(ttl))) && failClosed) {
            return new Decision(State.UNAVAILABLE, null);
        }
        return new Decision(State.ALLOWED, null);
    }

    private boolean applies(Punishment punishment) {
        return (punishment.getKind() == PunishmentKind.PUNISHMENT_KIND_MUTE
                || punishment.getKind() == PunishmentKind.PUNISHMENT_KIND_TEMPMUTE)
                && (punishment.getServerId().isEmpty() || punishment.getServerId().equals(server));
    }

    private static boolean isActive(Punishment punishment, Instant now) {
        return !punishment.hasRevokedAt() && expires(punishment).isAfter(now);
    }

    private static Instant expires(Punishment punishment) {
        return punishment.hasExpiresAt()
                ? Instant.ofEpochSecond(punishment.getExpiresAt().getSeconds(), punishment.getExpiresAt().getNanos())
                : Instant.MAX;
    }
}
