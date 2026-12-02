package us.jcedeno.nexus.survival;

import java.time.Duration;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.GetHostingConsoleRequest;
import us.jcedeno.nexus.proto.v1.GetHostingConsoleResponse;
import us.jcedeno.nexus.proto.v1.RunHostingCommandRequest;
import us.jcedeno.nexus.proto.v1.RunHostingCommandResponse;
import java.util.concurrent.CompletableFuture;

/** Sends console actions over the agent relay with the acting player's UUID. */
final class HostingConsole implements AutoCloseable {
    private final ConnectTransport transport;
    private final String serverId;

    HostingConsole(String serverId) {
        var access = ControlPlaneAccess.fromEnvironment(System.getenv());
        transport = new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(5), 128 << 10);
        this.serverId = serverId;
    }

    CompletableFuture<GetHostingConsoleResponse> logs(Player player, String cursor) {
        var request = GetHostingConsoleRequest.newBuilder().setId(serverId)
            .setActorUuid(player.getUniqueId().toString()).setCursor(cursor).build();
        return transport.call("HostingService", "GetHostingConsole", request, GetHostingConsoleResponse.parser(), true);
    }

    CompletableFuture<RunHostingCommandResponse> command(Player player, String command) {
        var request = RunHostingCommandRequest.newBuilder().setId(serverId)
            .setActorUuid(player.getUniqueId().toString()).setCommand(command).build();
        return transport.call("HostingService", "RunHostingCommand", request, RunHostingCommandResponse.parser(), false);
    }

    @Override
    public void close() { transport.close(); }
}
