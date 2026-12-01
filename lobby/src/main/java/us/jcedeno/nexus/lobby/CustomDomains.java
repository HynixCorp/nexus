package us.jcedeno.nexus.lobby;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import us.jcedeno.nexus.proto.v1.Server;

/**
 * Custom-domain rules the lobby explains to an owner. The control plane lists a hostname on a server only
 * while it is verified and routed. An unverified claim, and a challenge against a hostname another server
 * holds, last for a lease and are settled by DNS.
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

    /** The configured lease in hours, limited to a sensible range. */
    static int leaseHours(long configured) {
        return configured < 1 || configured > 24 * 30 ? DEFAULT_LEASE_HOURS : (int) configured;
    }
}
