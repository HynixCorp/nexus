package us.jcedeno.nexus.lobby;

import com.google.protobuf.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import us.jcedeno.nexus.proto.v1.PendingDomain;
import us.jcedeno.nexus.proto.v1.Server;

/**
 * Custom-domain rules the lobby explains to an owner. The control plane lists a hostname on a server only
 * while it is verified and routed. An unverified claim, and a challenge against a hostname another server
 * holds, last for a lease and are settled by DNS. The owner's view of a server lists those claims, and
 * verified domains the plan no longer covers, in {@code Server.pending_domains}.
 */
final class CustomDomains {
    /** Lease of an unverified claim when {@code domains.lease-hours} is not configured. */
    static final int DEFAULT_LEASE_HOURS = 72;

    private static final Pattern HOSTNAME = Pattern.compile(
        "(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private CustomDomains() {}

    /** The lower-case hostname without a trailing dot, or empty when the input is not a DNS name. */
    static Optional<String> normalize(String input) {
        String host = input.strip().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        return HOSTNAME.matcher(host).matches() ? Optional.of(host) : Optional.empty();
    }

    /** Whether the hostname is verified and currently routes to the server. */
    static boolean routed(Server server, String host) {
        return server.getHostnamesList().stream().anyMatch(host::equalsIgnoreCase);
    }

    /** The server's verified custom domains: every routed hostname except its dedicated address. */
    static List<String> verified(Server server, String dedicated) {
        return server.getHostnamesList().stream().filter(host -> !host.equalsIgnoreCase(dedicated)).toList();
    }

    /** How the lobby presents a reserved hostname that does not route. */
    enum Claim {
        /** Unverified claim on a hostname no other server holds. */
        PENDING,
        /** Unverified claim on a hostname another server holds. DNS proof moves the route. */
        CHALLENGE,
        /** Verified hostname kept reserved while the owner's plan does not cover it. */
        PAUSED;

        /** The language key suffix for this state. */
        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** The state of a pending domain as reported by the control plane. */
    static Claim claim(PendingDomain domain) {
        if (domain.getPlanBlocked() || domain.getVerified()) return Claim.PAUSED;
        return domain.getChallenge() ? Claim.CHALLENGE : Claim.PENDING;
    }

    /**
     * Whole hours left on a lease, rounded up so a live claim never reads zero, or empty when no lease
     * applies (verified domains and claims recorded before leases existed).
     */
    static OptionalLong hoursLeft(Timestamp lease, Instant now) {
        if (lease.getSeconds() == 0 && lease.getNanos() == 0) return OptionalLong.empty();
        Duration left = Duration.between(now, Instant.ofEpochSecond(lease.getSeconds(), lease.getNanos()));
        if (left.isNegative() || left.isZero()) return OptionalLong.of(0);
        return OptionalLong.of(left.plusHours(1).minusNanos(1).toHours());
    }

    /** The configured lease in hours, limited to a sensible range. */
    static int leaseHours(long configured) {
        return configured < 1 || configured > 24 * 30 ? DEFAULT_LEASE_HOURS : (int) configured;
    }
}
