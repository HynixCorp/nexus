package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import us.jcedeno.nexus.proto.v1.Punishment;
import us.jcedeno.nexus.proto.v1.PunishmentKind;

final class BanChecks {
    record Key(UUID player, String hash) {}

    private final AsyncCache<Key, List<Punishment>> cache;
    private final Function<Key, CompletableFuture<List<Punishment>>> lookup;
    private final Clock clock;

    BanChecks(Duration ttl, Ticker ticker, Clock clock,
              Function<Key, CompletableFuture<List<Punishment>>> lookup) {
        cache = Caffeine.newBuilder().maximumSize(20_000).expireAfterWrite(ttl).ticker(ticker).buildAsync();
        this.lookup = lookup;
        this.clock = clock;
    }

    CompletableFuture<Optional<Punishment>> check(Key key, String server) {
        return snapshot(key, 2).thenApply(punishments -> select(punishments, server, clock.instant()));
    }

    private CompletableFuture<List<Punishment>> snapshot(Key key, int retry) {
        var snapshot = cache.get(key, (ignored, executor) -> lookup.apply(key));
        return snapshot.thenCompose(punishments -> {
            if (cache.getIfPresent(key) == snapshot) return CompletableFuture.completedFuture(punishments);
            // An event may invalidate the entry while the HTTP snapshot is in flight.
            if (retry > 0) return snapshot(key, retry - 1);
            return CompletableFuture.failedFuture(new IllegalStateException("Moderation snapshot changed during lookup"));
        });
    }

    void invalidate(String player, boolean affectsIp) {
        if (affectsIp) cache.synchronous().invalidateAll();
        else cache.asMap().keySet().removeIf(key -> key.player().toString().equals(player));
    }

    static Optional<Punishment> select(List<Punishment> punishments, String server, Instant now) {
        return punishments.stream().filter(p -> ban(p.getKind()) && !p.hasRevokedAt()
                        && (p.getServerId().isEmpty() || p.getServerId().equals(server)) && expires(p).isAfter(now))
                .max(Comparator.comparing(BanChecks::expires).thenComparing(Punishment::getId));
    }

    static boolean ban(PunishmentKind kind) {
        return kind == PunishmentKind.PUNISHMENT_KIND_BAN || kind == PunishmentKind.PUNISHMENT_KIND_TEMPBAN;
    }

    static Instant expires(Punishment p) {
        return p.hasExpiresAt() ? Instant.ofEpochSecond(p.getExpiresAt().getSeconds(), p.getExpiresAt().getNanos()) : Instant.MAX;
    }

    static String addressHash(InetAddress address, byte[] key) {
        if (key.length == 0 || address == null) return "";
        byte[] bytes = address.getAddress();
        if (bytes.length == 16 && Arrays.equals(bytes, 0, 12,
                new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 255, (byte) 255}, 0, 12)) {
            bytes = Arrays.copyOfRange(bytes, 12, 16);
        }
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(hmac.doFinal(bytes));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Moderation IP hashing unavailable", failure);
        }
    }

    static String remaining(Punishment punishment, Instant now) {
        Duration duration = Duration.between(now, expires(punishment));
        long seconds = Math.max(1, duration.toSeconds() + (duration.getNano() == 0 ? 0 : 1));
        long days = seconds / 86_400;
        long hours = seconds % 86_400 / 3_600;
        long minutes = seconds % 3_600 / 60;
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m " + seconds % 60 + "s";
        return seconds + "s";
    }
}
