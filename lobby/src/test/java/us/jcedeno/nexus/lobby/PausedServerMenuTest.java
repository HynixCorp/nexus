package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.ServerPhase;

class PausedServerMenuTest {
    private final LobbyPlugin plugin = mock(LobbyPlugin.class);
    private final Player owner = mock(Player.class);
    private final Player guest = mock(Player.class);
    private final UUID ownerId = UUID.randomUUID();
    private final Server world = Server.newBuilder().setId("srv-castle").setDisplayName("Castle").setGameType("survival")
        .setOwnerUuid(ownerId.toString()).setPhase(ServerPhase.SERVER_PHASE_HIBERNATED).addTags("smp").build();
    private final Server paused = world.toBuilder().addTags(PlanPause.TAG).build();
    private ServerDirectoryMenus menus;

    @BeforeEach void setup() {
        plugin.ui = mock(LobbyUi.class);
        plugin.identity = mock(LobbyIdentity.class);
        when(owner.getUniqueId()).thenReturn(ownerId);
        when(guest.getUniqueId()).thenReturn(UUID.randomUUID());
        when(plugin.ui.gameIcon(anyString(), any())).thenReturn(Material.GRASS_BLOCK);
        when(plugin.ui.phase(any(), any())).thenReturn("Sleeping");
        menus = new ServerDirectoryMenus(plugin);
    }

    @Test void badgesAPausedServerAndTellsTheOwnerHowToResume() {
        menus.serverTitle(owner, paused);
        menus.lore(owner, paused, true);
        verify(plugin.ui).text(owner, "server.name-paused", "server", "Castle");
        verify(plugin.ui).text(owner, "server.paused.owner");
        // "Sleeping · join to wake" would be a false promise, and the raw marker is not a player-facing tag.
        verify(plugin.ui, never()).text(eq(owner), eq("server.phase"), any(String[].class));
        verify(plugin.ui).text(owner, "server.tags", "tags", "smp");
        assertThat(menus.serverIcon(paused)).isEqualTo(Material.BARRIER);
        assertThat(ServerDirectoryMenus.iconId(paused)).isEqualTo("server-paused");
    }

    @Test void tellsEveryoneElseThatTheOwnersPlanIsTheLimit() {
        menus.lore(guest, paused, false);
        verify(plugin.ui).text(guest, "server.paused.other");
        verify(plugin.ui, never()).text(guest, "server.paused.owner");
    }

    @Test void leavesCoveredServersUnchanged() {
        menus.serverTitle(owner, world);
        menus.lore(owner, world, true);
        verify(plugin.ui).text(owner, "server.name", "server", "Castle");
        verify(plugin.ui).text(owner, "server.phase", "phase", "Sleeping");
        verify(plugin.ui, never()).text(owner, "server.paused.owner");
        assertThat(menus.serverIcon(world)).isEqualTo(Material.GRASS_BLOCK);
        assertThat(ServerDirectoryMenus.iconId(world)).isEqualTo("server");
    }

    @Test void shipsEveryMessageThePauseAndDomainScreensUse() throws Exception {
        YamlConfiguration lang;
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/lang/en_US.yml"), StandardCharsets.UTF_8)) {
            lang = YamlConfiguration.loadConfiguration(reader);
        }
        for (String key : List.of(
            "server.name-paused", "server.paused.owner", "server.paused.other", "server.paused.options",
            "help.server.paused.options", "paused.owner", "paused.other", "paused.upgrade", "paused.upgrade-help", "paused.plans",
            "screen.domains", "manage.domain.title", "manage.domain.label", "manage.domain.help", "manage.domain.invalid",
            "manage.domain.instructions", "manage.domain.txt", "manage.domain.cname", "manage.domain.lease",
            "manage.domain.challenge", "manage.domain.verified", "manage.domain.add", "help.manage.domain.add",
            "manage.domain.none", "manage.domain.active", "manage.domain.active-help", "manage.domain.rules",
            "manage.domain.rule.lease", "manage.domain.rule.challenge", "manage.domain.rule.recheck", "manage.domain.rule.plan")) {
            assertThat(lang.getString("lobby." + key)).as(key).isNotBlank();
        }
        assertThat(lang.getString("lobby.server.paused.owner"))
            .contains("Paused:").contains("over your plan's limit — upgrade or free a slot");
    }
}
