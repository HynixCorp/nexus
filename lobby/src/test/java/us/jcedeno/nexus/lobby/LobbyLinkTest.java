package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.LinkCodeClient;
import us.jcedeno.nexus.client.NexusRpcException;

class LobbyLinkTest {
    private static final String DASHBOARD = "https://nexus.example.test/login";
    private final LobbyPlugin plugin = mock(LobbyPlugin.class);
    private final LinkCodeClient client = mock(LinkCodeClient.class);
    private final Clock clock = mock(Clock.class);
    private final Player player = mock(Player.class);
    private final LobbyPlayers.Session session = new LobbyPlayers.Session();
    private final LobbyLink link = new LobbyLink(plugin, client, clock);
    private final Instant now = Instant.parse("2026-12-01T20:10:00Z");
    private final CompletableFuture<LinkCodeClient.Code> request = new CompletableFuture<>();

    @BeforeEach void setup() {
        plugin.ui = mock(LobbyUi.class);
        plugin.players = mock(LobbyPlayers.class);
        var config = new YamlConfiguration();
        config.set("link.dashboard-url", DASHBOARD);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.players.session(player)).thenReturn(session);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn("Alex");
        when(player.isOnline()).thenReturn(true);
        when(clock.instant()).thenReturn(now);
        when(client.create(LobbyPlayers.ref(player))).thenReturn(request);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(plugin).main(any());
    }

    @Test void showsPrivateCodeAndLinkAndBlocksAnotherRequestUntilTheCodeExpires() {
        var code = Component.text("Code NEXUS7");
        var open = Component.text("Sign in");
        var timer = Component.text("1 second remaining");
        var expired = Component.text("Expired");
        when(plugin.ui.text(player, "link.code", "code", "NEXUS7")).thenReturn(code);
        when(plugin.ui.text(player, "link.open")).thenReturn(open);
        when(plugin.ui.text(player, "link.expires", "seconds", "1")).thenReturn(timer);
        when(plugin.ui.text(player, "link.expired")).thenReturn(expired);
        link.issue(player);
        link.issue(player);
        verify(plugin.ui).say(player, "link.pending");
        var expiresAt = now.plusSeconds(300);
        request.complete(new LinkCodeClient.Code("NEXUS7", expiresAt));
        verify(player).sendMessage(code.clickEvent(ClickEvent.copyToClipboard("NEXUS7")));
        verify(player).sendMessage(open.clickEvent(ClickEvent.openUrl(DASHBOARD)));
        when(clock.instant()).thenReturn(expiresAt.minusMillis(1));
        link.issue(player);
        verify(plugin.ui).say(player, "link.cooldown", "seconds", "1");
        assertThat(link.countdown(player, session)).isEqualTo(timer);
        when(clock.instant()).thenReturn(expiresAt);
        assertThat(link.countdown(player, session)).isEqualTo(expired);
        assertThat(link.countdown(player, session)).isNull();
        verify(client, times(1)).create(LobbyPlayers.ref(player));
    }

    @Test void missingAuthEndpointGetsAPlayerFacingMessageAndARequestCooldown() {
        link.issue(player);
        request.completeExceptionally(new NexusRpcException("unimplemented", "AuthService disabled"));
        verify(plugin.ui).say(player, "link.unavailable");
        link.issue(player);
        verify(plugin.ui).say(player, "link.cooldown", "seconds", "10");
        assertThat(link.countdown(player, session)).isNull();
        verify(client, times(1)).create(LobbyPlayers.ref(player));
    }

    @Test void dropsTheCodeIfThePlayerReconnectsBeforeDelivery() {
        link.issue(player);
        var reconnected = new LobbyPlayers.Session();
        when(plugin.players.session(player)).thenReturn(reconnected);
        request.complete(new LinkCodeClient.Code("NEXUS7", now.plusSeconds(300)));
        verify(player, never()).sendMessage(any(Component.class));
        assertThat(link.countdown(player, reconnected)).isNull();
        link.issue(player);
        verify(plugin.ui).say(player, "link.cooldown", "seconds", "300");
    }

    @Test void validatesTheDashboardBeforeRequestingCodes() {
        plugin.getConfig().set("link.dashboard-url", "https://user@example.test/login");
        link.issue(player);
        verify(plugin.ui).say(player, "link.unconfigured");
        verifyNoInteractions(client);
    }
}
