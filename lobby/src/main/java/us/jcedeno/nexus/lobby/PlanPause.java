package us.jcedeno.nexus.lobby;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.Server;

/**
 * Reads the control plane's plan-pause marker. A server its owner's plan no longer covers is kept and
 * hibernated, carries the {@code over-quota} tag and refuses {@code StartServer} with
 * {@code failed_precondition} until the plan covers it again.
 */
final class PlanPause {
    /** Tag the control plane adds to {@code Server.tags} while a server is paused. */
    static final String TAG = "over-quota";

    private PlanPause() {}

    /** Whether the server is currently paused by its owner's plan. */
    static boolean marks(Server server) {
        return server.getTagsList().contains(TAG);
    }

    /** The server's tags without the pause marker, which menus render as a badge instead. */
    static List<String> visibleTags(Server server) {
        return server.getTagsList().stream().filter(tag -> !tag.equals(TAG)).toList();
    }

    /**
     * Whether a start or wake was refused because of the owner's plan. The control plane tells owners and
     * members so in the error text. A guest gets a generic refusal, so the marker on the last known server
     * decides.
     */
    static boolean refused(Throwable failure, Server lastKnown) {
        if (!(LobbyPlugin.cause(failure) instanceof NexusRpcException rpc) || !rpc.code().equals("failed_precondition")) {
            return false;
        }
        String detail = rpc.getMessage();
        return marks(lastKnown) || detail != null && detail.contains("current plan");
    }

    /** The configured upgrade page when it is an absolute HTTPS link. */
    static Optional<String> upgradeLink(String configured) {
        if (configured == null || configured.isBlank()) return Optional.empty();
        try {
            URI uri = URI.create(configured.strip());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                ? Optional.of(uri.toString()) : Optional.empty();
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }
}
