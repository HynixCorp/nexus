package us.jcedeno.nexus.cosmetics;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.core.identity.IdentityCosmetics;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;

final class IdentityDisplay implements CosmeticIdentity, IdentityCosmetics, Listener {
    private final Catalog catalog;
    private final Loadouts loadouts;
    private final Predicate<UUID> hidesOthers;
    private final Map<UUID, Component> listNames = new HashMap<>();

    IdentityDisplay(Catalog catalog, Loadouts loadouts, Predicate<UUID> hidesOthers) {
        this.catalog = catalog;
        this.loadouts = loadouts;
        this.hidesOthers = hidesOthers;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void decorateChat(AsyncChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        var snapshot = loadouts.snapshot(id);
        if (snapshot == null) return;
        var color = snapshot.equipped(catalog, Slot.CHAT_COLOR);
        var title = snapshot.equipped(catalog, Slot.TITLE);
        if (color == null && title == null) return;
        ChatRenderer previous = event.renderer();
        event.renderer((sender, name, message, viewer) -> {
            if (hidden(id, viewer)) return previous.render(sender, name, message, viewer);
            return previous.render(sender, decorateName(name, color, title), decorateMessage(message, color), viewer);
        });
    }

    @Override
    public Style style(UUID subject, Audience viewer) {
        var snapshot = loadouts.snapshot(subject);
        if (snapshot == null || hidden(subject, viewer)) return Style.NONE;
        var color = snapshot.equipped(catalog, Slot.CHAT_COLOR);
        var title = snapshot.equipped(catalog, Slot.TITLE);
        return new Style(color == null ? null : color.nameColor(), title == null ? null : title.badge());
    }

    @Override
    public Component name(UUID subject, Audience viewer, Component name) {
        var snapshot = loadouts.snapshot(subject);
        return snapshot == null || hidden(subject, viewer) ? name
            : decorateName(name, snapshot.equipped(catalog, Slot.CHAT_COLOR), snapshot.equipped(catalog, Slot.TITLE));
    }

    @Override
    public Component message(UUID subject, Audience viewer, Component message) {
        var snapshot = loadouts.snapshot(subject);
        return snapshot == null || hidden(subject, viewer) ? message
            : decorateMessage(message, snapshot.equipped(catalog, Slot.CHAT_COLOR));
    }

    private boolean hidden(UUID subject, Audience viewer) {
        return viewer instanceof Player player && !subject.equals(player.getUniqueId())
            && hidesOthers.test(player.getUniqueId());
    }

    private static Component decorateName(Component name, Catalog.Item color, Catalog.Item title) {
        Component styled = color == null ? name : name.colorIfAbsent(color.nameColor());
        return title == null ? styled : Component.empty().append(styled).append(Component.space()).append(title.badge());
    }

    private static Component decorateMessage(Component message, Catalog.Item color) {
        return color == null ? message : message.colorIfAbsent(color.chatColor());
    }

    void updateStandaloneTab(Player player) {
        UUID id = player.getUniqueId();
        Component plain = Component.text(player.getName());
        Component current = player.playerListName();
        Component ours = listNames.get(id);
        if (ours == null ? current != null && !current.equals(plain) : !ours.equals(current)) return;
        Component next = name(id, player, plain);
        if (next.equals(plain)) {
            clearStandaloneTab(player);
        } else if (!next.equals(ours)) {
            player.playerListName(next);
            listNames.put(id, next);
        }
    }

    void clearStandaloneTab(Player player) {
        Component ours = listNames.remove(player.getUniqueId());
        if (ours != null && ours.equals(player.playerListName())) player.playerListName(null);
    }
}
