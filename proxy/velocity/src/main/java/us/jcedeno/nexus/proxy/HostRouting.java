package us.jcedeno.nexus.proxy;

import java.net.IDN;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import us.jcedeno.nexus.proto.v1.ResolveHostResponse;

/** Classifies handshake hosts without DNS and translates the control-plane decision. */
final class HostRouting {
    enum Action { DENY, UNKNOWN, CONNECT, WAIT, UNAVAILABLE }

    static String normalize(String input) {
        String host = input.strip();
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        try {
            return IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    static Optional<String> dedicated(String input, Set<String> defaults) {
        String host = normalize(input);
        if (!host.contains(".") || host.endsWith(".") || host.length() > 253 || defaults.contains(host)
                || host.matches("(?i)(?:[0-9]+|0x[0-9a-f]+)(?:\\.(?:[0-9]+|0x[0-9a-f]+))*")) {
            return Optional.empty();
        }
        return Optional.of(host);
    }

    static Action action(ResolveHostResponse reply) {
        if (!reply.getDenyReason().isEmpty()) return Action.DENY;
        if (!reply.hasServer()) return Action.UNKNOWN;
        return switch (reply.getServer().getPhase()) {
            case SERVER_PHASE_READY -> Action.CONNECT;
            case SERVER_PHASE_HIBERNATED, SERVER_PHASE_PENDING, SERVER_PHASE_RESTORING,
                    SERVER_PHASE_STARTING -> Action.WAIT;
            default -> Action.UNAVAILABLE;
        };
    }

    private HostRouting() {}
}
