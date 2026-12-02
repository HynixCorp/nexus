package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.core.roles.RoleDisplay;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.testing.PaperExtension;

class IdentityDisplayTest {
    @RegisterExtension static final PaperExtension PAPER = new PaperExtension();
    private final Catalog catalog = Catalog.load(CatalogTest.yaml());

    @Test
    void wrapsRolesAndGameFormatAndHonoursTheRecipientsPreference() {
        var author = PAPER.server().addPlayer("Staff");
        var viewer = PAPER.server().addPlayer("Viewer");
        UUID id = author.getUniqueId();
        var roles = new RoleDisplay(new RoleFormat(), true, true, ignored -> RoleCatalog.defaults().display(Set.of("helper")));
        var identity = display(author, Set.of(viewer.getUniqueId()));
        ChatRenderer game = (sender, name, message, audience) -> Component.text("[Game] ").append(name)
            .append(Component.text(": ")).append(message);
        var message = Component.text("Hello");
        var chat = new AsyncChatEvent(false, author, new HashSet<>(Set.of(viewer, author)), game, message, message, null);
        roles.onChat(chat);
        identity.decorateChat(chat);
        assertThat(plain(chat.renderer().render(author, author.name(), message, author)))
            .isEqualTo("[Game] HELPER Staff [EXPLORER]: Hello");
        assertThat(plain(chat.renderer().render(author, author.name(), message, viewer)))
            .isEqualTo("[Game] HELPER Staff: Hello");
        assertThat(identity.message(id, author, message).color()).isEqualTo(catalog.find("mint-chat").chatColor());
        assertThat(identity.message(id, author, message.color(NamedTextColor.RED)).color()).isEqualTo(NamedTextColor.RED);
    }

    @Test
    void standaloneTabOnlyWritesNamesItOwns() {
        var player = PAPER.server().addPlayer("Cosmetic");
        var identity = display(player, Set.of());
        identity.updateStandaloneTab(player);
        assertThat(plain(player.playerListName())).isEqualTo("Cosmetic [EXPLORER]");
        player.playerListName(Component.text("Team Cosmic", NamedTextColor.RED));
        identity.updateStandaloneTab(player);
        identity.clearStandaloneTab(player);
        assertThat(plain(player.playerListName())).isEqualTo("Team Cosmic");
    }

    private IdentityDisplay display(Player player, Set<UUID> hidden) {
        var cache = new Loadouts(new OwnershipProvider.Development(catalog), Runnable::run, Runnable::run,
            failure -> { throw new AssertionError(failure); });
        UUID id = player.getUniqueId();
        cache.join(id);
        cache.change(id, catalog.find("mint-chat"), true, ignored -> {});
        cache.change(id, catalog.find("explorer-badge"), true, ignored -> {});
        return new IdentityDisplay(catalog, cache, hidden::contains);
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static final class RoleFormat implements Messages {
        @Override public Component parse(String text, TagResolver... resolvers) {
            return MiniMessage.miniMessage().deserialize(text, resolvers);
        }

        @Override public Component translate(Audience audience, String key, TagResolver... resolvers) {
            assertThat(key).isEqualTo(RoleDisplay.FORMAT_KEY);
            return parse("<role><name>", resolvers);
        }

        @Override public void send(Audience audience, String key, TagResolver... resolvers) {}

        @Override public void registerBundle(Plugin plugin) {}
    }
}
