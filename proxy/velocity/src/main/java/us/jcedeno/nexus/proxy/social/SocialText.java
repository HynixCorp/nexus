package us.jcedeno.nexus.proxy.social;

import java.util.Locale;
import java.util.function.BiFunction;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import us.jcedeno.nexus.proto.v1.GuildRole;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.SocialPrivacy;
import us.jcedeno.nexus.proto.v1.SocialSettings;

final class SocialText {
    private final BiFunction<String, String[], Component> templates;

    SocialText(BiFunction<String, String[], Component> templates) { this.templates = templates; }

    Component render(String key, String... values) { return templates.apply(key, values); }

    Component friendRequest(PlayerRef player) {
        return invite(render("social-friend-request", "name", name(player)), "/friend", player.getUuid());
    }

    Component partyInvite(PlayerRef player, String group) {
        return invite(render("social-party-invite", "name", name(player)), "/party", group);
    }

    Component guildInvite(PlayerRef player, String group, String name) {
        return invite(render(name.isBlank() ? "social-guild-invite-pending" : "social-guild-invite",
                "name", name(player), "guild", name), "/guild", group);
    }

    Component guildRequest(PlayerRef player, String guild) {
        String target = player.getUuid();
        return render("social-guild-request", "name", name(player), "guild", guild)
                .append(button("social-accept", "/guild approve " + target))
                .append(button("social-deny", "/guild decline " + target));
    }

    private Component invite(Component message, String command, String id) {
        return message.append(button("social-accept", command + " accept " + id))
                .append(button("social-deny", command + " deny " + id));
    }

    private Component button(String key, String command) {
        return render(key).clickEvent(ClickEvent.runCommand(command));
    }

    Component dm(String key, PlayerRef player, String message, String evidence) {
        return render(key, "name", name(player), "message", message)
                .append(render("social-evidence").clickEvent(ClickEvent.copyToClipboard(evidence))
                        .hoverEvent(HoverEvent.showText(render("social-evidence-hint", "reference", evidence))));
    }

    Component settings(SocialSettings settings) {
        return render("social-settings", "requests", privacy(settings.getFriendRequests()),
                "messages", privacy(settings.getPrivateMessages()),
                "notifications", settings.getFriendNotifications() ? "on" : "off");
    }

    private static String privacy(SocialPrivacy value) {
        return value.name().replace("SOCIAL_PRIVACY_", "").toLowerCase(Locale.ROOT);
    }

    static String name(PlayerRef player) { return player.getName().isBlank() ? player.getUuid() : player.getName(); }

    static String role(GuildRole value) { return value.name().replace("GUILD_ROLE_", "").toLowerCase(Locale.ROOT); }
}
