package us.jcedeno.nexus.core.roles;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.client.testing.FakeControlPlaneClient;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.proto.v1.PlayerRolesEvent;
import us.jcedeno.nexus.testing.PaperExtension;

class PaperRolesTest {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final PaperRoles.Settings SETTINGS = new PaperRoles.Settings(Duration.ZERO, Duration.ofSeconds(60), true, true);

    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final FakeControlPlaneClient api = new FakeControlPlaneClient();
    private final FakeNexusEvents bus = new FakeNexusEvents();
    private final AtomicReference<JavaPlugin> owner = new AtomicReference<>();
    private PaperRoles roles;

    private void start(RoleCatalog catalog) {
        paper.enable(plugin -> {
            owner.set(plugin);
            Schedulers.initialize(plugin);
            roles = new PaperRoles(plugin, new FormatMessages(), api, false, bus, catalog, SETTINGS);
            roles.register();
        });
    }

    private void tick() {
        paper.server().getScheduler().performTicks(2);
    }

    private void announce(PlayerMock player, String... held) {
        api.setRoles(player.getUniqueId().toString(), List.of(held)).join();
        bus.publish(NexusEvents.SUBJECT_PLAYER_ROLES, PlayerRolesEvent.newBuilder()
            .setPlayerUuid(player.getUniqueId().toString()).addAllRoles(List.of(held)).build());
        tick();
    }

    @Test void appliesRefreshesAndRemovesTheBundleWithoutTouchingOtherAttachments() {
        start(RoleCatalog.defaults());
        var helperId = java.util.UUID.nameUUIDFromBytes("OfflinePlayer:Helper".getBytes());
        api.setRoles(helperId.toString(), List.of("helper")).join();
        PlayerMock player = new PlayerMock(paper.server(), "Helper", helperId);
        paper.server().addPlayer(player);
        tick();

        assertThat(player.hasPermission("nexus.moderation.kick")).isTrue();
        assertThat(player.hasPermission("nexus.moderation.ban")).isFalse();
        assertThat(roles.roles(helperId)).containsExactly("helper");

        // Another plugin's grant, like a survival world's admin attachment, coexists with the role bundle.
        Plugin world = paper.server().getPluginManager().getPlugins()[0];
        PermissionAttachment worldGrant = player.addAttachment(world);
        worldGrant.setPermission("minecraft.command.time", true);

        announce(player, "moderator", "host");
        assertThat(player.hasPermission("nexus.moderation.ban")).isTrue();
        assertThat(player.hasPermission("nexus.uhc.host")).isTrue();
        assertThat(player.hasPermission("minecraft.command.time")).isTrue();

        announce(player);
        assertThat(player.hasPermission("nexus.moderation.kick")).as("no role, no staff powers").isFalse();
        assertThat(player.hasPermission("minecraft.command.time")).isTrue();
        assertThat(roles.granted(helperId)).isEmpty();

        announce(player, "builder");
        assertThat(player.hasPermission("nexus.lobby.build")).isTrue();
        player.disconnect();
        tick();
        assertThat(roles.granted(helperId)).isEmpty();
        assertThat(player.hasPermission("nexus.lobby.build")).isFalse();
        assertThat(player.hasPermission("minecraft.command.time")).isTrue();
    }

    @Test void periodicReconciliationHealsAMissedEvent() {
        start(RoleCatalog.defaults());
        PlayerMock player = paper.server().addPlayer("Quiet");
        tick();
        assertThat(player.hasPermission("nexus.moderation.warn")).isFalse();

        api.setRoles(player.getUniqueId().toString(), List.of("helper")).join();
        roles.reconcile();
        tick();
        assertThat(player.hasPermission("nexus.moderation.warn")).isTrue();
    }

    @Test void tabListShowsTheDisplayRoleUnlessAnotherPluginOwnsTheName() {
        start(RoleCatalog.defaults());
        PlayerMock staff = paper.server().addPlayer("Staff");
        announce(staff, "host", "moderator");
        assertThat(PLAIN.serialize(staff.playerListName())).isEqualTo("MOD Staff");

        announce(staff);
        assertThat(PLAIN.serialize(staff.playerListName())).isEqualTo("Staff");

        PlayerMock teamed = paper.server().addPlayer("Teamed");
        teamed.playerListName(Component.text("[Red] Teamed"));
        announce(teamed, "admin");
        assertThat(PLAIN.serialize(teamed.playerListName())).isEqualTo("[Red] Teamed");
    }

    @Test void chatWrapsTheInstalledRendererWithTheRolePrefix() {
        start(RoleCatalog.defaults());
        PlayerMock staff = paper.server().addPlayer("Staff");
        announce(staff, "helper");
        PlayerMock viewer = paper.server().addPlayer("Viewer");
        io.papermc.paper.chat.ChatRenderer game = (source, name, message, audience) ->
            Component.text("[Game] ").append(name).append(Component.text(": ")).append(message);
        var chat = new io.papermc.paper.event.player.AsyncChatEvent(false, staff, new java.util.HashSet<>(java.util.Set.of(viewer)),
            game, Component.text("hello"), Component.text("hello"), null);

        paper.server().getPluginManager().callEvent(chat);

        assertThat(PLAIN.serialize(chat.renderer().render(staff, staff.name(), chat.message(), viewer)))
            .isEqualTo("[Game] HELPER Staff: hello");
        var plain = new io.papermc.paper.event.player.AsyncChatEvent(false, viewer, new java.util.HashSet<>(java.util.Set.of(staff)),
            game, Component.text("hi"), Component.text("hi"), null);
        paper.server().getPluginManager().callEvent(plain);
        assertThat(PLAIN.serialize(plain.renderer().render(viewer, viewer.name(), plain.message(), staff)))
            .as("a player without a display role keeps the game's format").isEqualTo("[Game] Viewer: hi");
    }

    @Test void serverOverrideChangesNodesAndPrefixes() throws Exception {
        paper.enable(plugin -> owner.set(plugin));
        var folder = owner.get().getDataFolder().toPath();
        Files.createDirectories(folder);
        Files.writeString(folder.resolve(RoleCatalog.OVERRIDE_FILE), """
            {"roles": [{"id": "media", "prefix": "<gold>CREATOR</gold> ", "permissions": ["nexus.example.perk"]}]}
            """);
        var catalog = PaperRoles.loadCatalog(owner.get());
        assertThat(catalog.role("media").orElseThrow().permissions()).containsExactly("nexus.example.perk");

        Files.writeString(folder.resolve(RoleCatalog.OVERRIDE_FILE), "{ broken");
        assertThat(PaperRoles.loadCatalog(owner.get()).roles()).as("a malformed override falls back to the catalog")
            .isEqualTo(RoleCatalog.defaults().roles());
    }

    /** Renders the role display format the way NexusCore's bundle defines it. */
    private static final class FormatMessages implements Messages {
        @Override public Component parse(String miniMessage, TagResolver... resolvers) {
            return MiniMessage.miniMessage().deserialize(miniMessage, resolvers);
        }

        @Override public Component translate(Audience audience, String key, TagResolver... resolvers) {
            return parse(key.equals(RoleDisplay.FORMAT_KEY) ? "<role><name>" : key, resolvers);
        }

        @Override public void send(Audience audience, String key, TagResolver... resolvers) {
            audience.sendMessage(translate(audience, key, resolvers));
        }

        @Override public void registerBundle(Plugin plugin) { }
    }
}
