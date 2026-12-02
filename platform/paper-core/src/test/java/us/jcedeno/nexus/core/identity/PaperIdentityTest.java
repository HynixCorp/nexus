package us.jcedeno.nexus.core.identity;

import static org.assertj.core.api.Assertions.assertThat;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.core.roles.RoleDisplay;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;
import us.jcedeno.nexus.proto.v1.SupporterPerks;
import us.jcedeno.nexus.testing.PaperExtension;

class PaperIdentityTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Component TITLE = Component.text("Explorer");
    private PaperIdentity identity;

    private void start(List<IdentityFormat.Part> order) {
        paper.enable(plugin -> {
            identity = new PaperIdentity(plugin, new FormatMessages(), order, true, true, true, true, true, true);
            identity.register();
            plugin.getServer().getServicesManager().register(IdentityCosmetics.class, (subject, viewer) ->
                viewer instanceof Player player && player.getName().equals("Hidden") ? IdentityCosmetics.Style.NONE
                    : new IdentityCosmetics.Style(NamedTextColor.LIGHT_PURPLE, TITLE), plugin, ServicePriority.Normal);
        });
    }

    @AfterEach void stop() {
        if (identity != null) identity.close();
    }

    @Test void compositionKeepsTeamNamesAndAppliesViewerSpecificStyles() {
        start(IdentityFormat.DEFAULT_ORDER);
        var subject = paper.server().addPlayer("Staff");
        var viewer = paper.server().addPlayer("Viewer");
        identity.role(subject, RoleCatalog.defaults().role("moderator").orElseThrow());
        identity.remote(subject, supporter("gold"), "EG");
        identity.updateDisplays();
        assertThat(PLAIN.serialize(subject.playerListName())).isEqualTo("MOD [Lantern] Staff [EG]");
        var nameTag = subject.getScoreboard().getEntryTeam(subject.getName());
        assertThat(nameTag).isNotNull();
        String ownedTeamName = nameTag.getName();
        assertThat(PLAIN.serialize(nameTag.prefix())).isEqualTo("MOD [Lantern] ");
        assertThat(PLAIN.serialize(nameTag.suffix())).isEqualTo(" [EG]");
        assertThat(nameTag.color()).isEqualTo(NamedTextColor.LIGHT_PURPLE);

        var hidden = paper.server().addPlayer("Hidden");
        identity.updateDisplays();
        var plain = Component.text("Staff");
        var rendered = render(subject, viewer, plain);
        assertThat(PLAIN.serialize(rendered)).isEqualTo("MOD [Lantern] Staff [EG]: hi");
        assertThat(textWithin(rendered, "Staff").color()).isEqualTo(NamedTextColor.LIGHT_PURPLE);
        assertThat(textWithin(rendered, "Staff").hoverEvent()).isEqualTo(HoverEvent.showText(TITLE));
        assertThat(textWithin(render(subject, hidden, plain), "Staff").hoverEvent()).isNull();

        var board = subject.getScoreboard();
        var red = board.registerNewTeam("red");
        red.color(NamedTextColor.RED);
        red.prefix(Component.text("[Red] "));
        red.addEntry(subject.getName());
        var matchTabName = Component.text("Red Staff", NamedTextColor.RED);
        subject.playerListName(matchTabName);
        identity.updateDisplays();
        assertThat(subject.playerListName()).isEqualTo(matchTabName);
        assertThat(board.getEntryTeam("Staff")).isEqualTo(red);
        assertThat(red.color()).isEqualTo(NamedTextColor.RED);
        assertThat(red.prefix()).isEqualTo(Component.text("[Red] "));
        assertThat(textWithin(render(subject, viewer, matchTabName), "Red Staff").color()).isEqualTo(NamedTextColor.RED);
        assertThat(board.getTeam(ownedTeamName)).isNull();
    }

    @Test void configuredOrderIsUsedAndAbsentSourcesDoNotLeaveSpacing() {
        start(IdentityFormat.order(List.of("rank", "name", "role")));
        var subject = paper.server().addPlayer("Staff");
        var viewer = paper.server().addPlayer("Hidden");
        identity.role(subject, RoleCatalog.defaults().role("helper").orElseThrow());
        identity.remote(subject, new SupporterIdentity(Component.text("[Lantern] "), null, null), "ignored");
        var name = Component.text("Staff ");
        assertThat(PLAIN.serialize(render(subject, viewer, name))).isEqualTo("[Lantern] Staff HELPER : hi");
        identity.remote(subject, SupporterIdentity.NONE, "");
        identity.role(subject, null);
        assertThat(PLAIN.serialize(render(subject, viewer, Component.text("Staff")))).isEqualTo("Staff: hi");
    }

    @Test void undecoratedNameTagRetainsCosmeticColorWhenPresent() {
        var format = new IdentityFormat(new FormatMessages(), IdentityFormat.DEFAULT_ORDER);
        var undecorated = format.nameTag(Audience.empty(), IdentityFormat.Tags.EMPTY, null);
        assertThat(undecorated.empty()).isTrue();
        var color = format.nameTag(Audience.empty(), IdentityFormat.Tags.EMPTY, NamedTextColor.LIGHT_PURPLE);
        assertThat(color.empty()).isFalse();
        assertThat(color.prefix()).isEqualTo(Component.empty());
        assertThat(color.suffix()).isEqualTo(Component.empty());
        assertThat(color.color()).isEqualTo(NamedTextColor.LIGHT_PURPLE);
    }

    @Test void supporterChatColorFollowsActiveEntitlementAndRespectsFormatting() {
        start(IdentityFormat.DEFAULT_ORDER);
        var subject = paper.server().addPlayer("Supporter");
        var viewer = paper.server().addPlayer("Hidden");
        var cosmeticsViewer = paper.server().addPlayer("Visible");
        var plain = Component.text("Supporter");
        var aqua = supporter("aqua");
        identity.remote(subject, aqua, "");
        identity.updateDisplays();
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isEqualTo(NamedTextColor.AQUA);
        assertThat(textWithin(render(subject, cosmeticsViewer, plain), "Supporter").color()).isEqualTo(NamedTextColor.LIGHT_PURPLE);
        assertThat(textWithin(subject.playerListName(), "Supporter").color()).isNull();
        assertThat(textWithin(render(subject, viewer, plain.color(NamedTextColor.RED)), "Supporter").color())
            .isEqualTo(NamedTextColor.RED);

        var board = subject.getScoreboard();
        board.getEntryTeam(subject.getName()).removeEntry(subject.getName());
        board.registerNewTeam("game").addEntry(subject.getName());
        identity.updateDisplays();
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isNull();
        board.getTeam("game").unregister();
        identity.updateDisplays();

        identity.role(subject, RoleCatalog.defaults().role("helper").orElseThrow());
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isNull();
        identity.role(subject, null);
        identity.remote(subject, new SupporterIdentity(aqua.prefix(), aqua.chatColor(), Instant.EPOCH), "");
        assertThat(PLAIN.serialize(render(subject, viewer, plain))).isEqualTo("Supporter: hi");
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isNull();
        identity.remote(subject, supporter("gold"), "");
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isEqualTo(NamedTextColor.GOLD);
        identity.remote(subject, SupporterIdentity.from(EconomyEntitlements.getDefaultInstance(), new FormatMessages()), "");
        assertThat(textWithin(render(subject, viewer, plain), "Supporter").color()).isNull();
    }

    private static SupporterIdentity supporter(String color) {
        return SupporterIdentity.from(EconomyEntitlements.newBuilder()
            .setSupporter(SupporterPerks.newBuilder().setPrefix("[Lantern] ").setChatColor(color))
            .build(), new FormatMessages());
    }

    private Component render(Player subject, Player viewer, Component name) {
        var event = new AsyncChatEvent(false, subject, new HashSet<>(Set.of(viewer)),
            (source, senderName, message, audience) -> senderName.append(Component.text(": ")).append(message),
            Component.text("hi"), Component.text("hi"), null);
        paper.server().getPluginManager().callEvent(event);
        return event.renderer().render(subject, name, event.message(), viewer);
    }

    private static Component textWithin(Component component, String text) {
        if (component instanceof net.kyori.adventure.text.TextComponent literal && literal.content().contains(text)) {
            return component;
        }
        for (Component child : component.children()) {
            Component match = textWithin(child, text);
            if (match != null) return match;
        }
        return null;
    }

    private static final class FormatMessages implements Messages {
        @Override public Component parse(String message, TagResolver... tags) {
            return MiniMessage.miniMessage().deserialize(message, tags);
        }

        @Override public Component translate(Audience audience, String key, TagResolver... tags) {
            return parse(key.equals(RoleDisplay.FORMAT_KEY) ? "<role><name>" : " [<tag>]", tags);
        }

        @Override public void send(Audience audience, String key, TagResolver... tags) {
            audience.sendMessage(translate(audience, key, tags));
        }

        @Override public void registerBundle(Plugin plugin) {}
    }
}
