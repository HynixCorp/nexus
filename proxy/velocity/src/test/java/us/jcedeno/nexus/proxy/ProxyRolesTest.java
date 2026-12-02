package us.jcedeno.nexus.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.event.EventManager;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.permission.Tristate;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.client.testing.FakeControlPlaneClient;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.proto.v1.PlayerProfile;
import us.jcedeno.nexus.proto.v1.PlayerRolesEvent;

class ProxyRolesTest {
    private static final UUID STAFF = UUID.fromString("827a9d10-dcdb-3541-b7fb-fc63105384cf");

    @Test void bundleNodesAreTrueAndEveryOtherNodeDefersToThePreviousFunction() {
        Set<String> bundle = new HashSet<>(Set.of("nexus.moderation.kick"));
        PermissionFunction luckPerms = node -> switch (node) {
            case "luckperms.only" -> Tristate.TRUE;
            case "explicitly.denied" -> Tristate.FALSE;
            default -> Tristate.UNDEFINED;
        };
        var function = new RolePermissionFunction(() -> bundle, luckPerms);

        assertThat(function.getPermissionValue("nexus.moderation.kick")).isEqualTo(Tristate.TRUE);
        assertThat(function.getPermissionValue("luckperms.only")).isEqualTo(Tristate.TRUE);
        assertThat(function.getPermissionValue("explicitly.denied")).isEqualTo(Tristate.FALSE);
        assertThat(function.getPermissionValue("nexus.moderation.ban")).isEqualTo(Tristate.UNDEFINED);
        bundle.add("nexus.moderation.ban");
        assertThat(function.getPermissionValue("nexus.moderation.ban")).as("read on every check").isEqualTo(Tristate.TRUE);
    }

    @Test void loginEventsAndDisconnectKeepThePlayersBundleCurrent(@TempDir Path dir) {
        var proxy = mock(ProxyServer.class);
        when(proxy.getEventManager()).thenReturn(mock(EventManager.class));
        var plugin = new NexusProxyPlugin(proxy, NOPLogger.NOP_LOGGER, dir);
        var bus = new FakeNexusEvents();
        plugin.events = bus;
        var api = new FakeControlPlaneClient();
        var roles = new ProxyRoles(plugin, api, RoleCatalog.defaults());
        roles.start();
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(STAFF);

        var setup = new PermissionsSetupEvent(player, subject -> PermissionFunction.ALWAYS_UNDEFINED);
        roles.onPermissionsSetup(setup);
        PermissionFunction function = setup.createFunction(player);
        assertThat(function.getPermissionValue("nexus.moderation.warn")).isEqualTo(Tristate.UNDEFINED);

        long ticket = roles.loginTicket();
        roles.login(player, PlayerProfile.newBuilder().setUuid(STAFF.toString()).addRoles("helper").build(), ticket);
        assertThat(function.getPermissionValue("nexus.moderation.warn")).isEqualTo(Tristate.TRUE);
        assertThat(function.getPermissionValue("nexus.moderation.ban")).isEqualTo(Tristate.UNDEFINED);

        api.setRoles(STAFF.toString(), List.of("moderator", "host")).join();
        bus.publish(NexusEvents.SUBJECT_PLAYER_ROLES, PlayerRolesEvent.newBuilder().setPlayerUuid(STAFF.toString())
            .addRoles("moderator").addRoles("host").build());
        assertThat(function.getPermissionValue("nexus.moderation.ban")).isEqualTo(Tristate.TRUE);
        assertThat(function.getPermissionValue("nexus.uhc.host")).isEqualTo(Tristate.TRUE);

        api.setRoles(STAFF.toString(), List.of()).join();
        bus.publish(NexusEvents.SUBJECT_PLAYER_ROLES, PlayerRolesEvent.newBuilder().setPlayerUuid(STAFF.toString()).build());
        assertThat(function.getPermissionValue("nexus.moderation.warn")).as("no role, no staff powers").isEqualTo(Tristate.UNDEFINED);

        api.setRoles(STAFF.toString(), List.of("admin")).join();
        roles.login(player, null, roles.loginTicket());
        assertThat(roles.bundle(STAFF)).contains("nexus.proxy.admin");
        roles.onRolesDisconnect(new DisconnectEvent(player, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN));
        assertThat(roles.bundle(STAFF)).isEmpty();
        assertThat(function.getPermissionValue("nexus.proxy.admin")).isEqualTo(Tristate.UNDEFINED);
        roles.close();
    }

    @Test void overrideFileAdjustsTheProxyBundle(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(RoleCatalog.OVERRIDE_FILE), """
            {"roles": [{"id": "helper", "permissions": ["-nexus.moderation.kick", "velocity.command.server"]}]}
            """);
        var catalog = ProxyRoles.loadCatalog(dir, NOPLogger.NOP_LOGGER);
        assertThat(catalog.permissions(List.of("helper"))).contains("velocity.command.server").doesNotContain("nexus.moderation.kick");
    }
}
