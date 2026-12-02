package us.jcedeno.nexus.core.roles;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.client.roles.RoleDefinition;
import us.jcedeno.nexus.core.text.Messages;

/**
 * Shows the prefix of a player's highest display role before their name in chat and the tab list. The format is
 * the {@value #FORMAT_KEY} message.
 *
 * <p>Chat wraps whatever renderer is installed, so a game's own chat format keeps working and receives the
 * decorated name. The tab-list name is only set while it still holds the player's plain name or the name this
 * class set, so a game that colours the tab list by team keeps control of it.
 */
public final class RoleDisplay implements Listener {
    /** Message key of the decorated name, with {@code <role>} (the role prefix) and {@code <name>} placeholders. */
    public static final String FORMAT_KEY = "nexuscore:roles.display-name";
    private final Messages messages;
    private final boolean chat;
    private final boolean tabList;
    private final Function<UUID, Optional<RoleDefinition>> displayRole;
    private final Map<String, Component> prefixes = new ConcurrentHashMap<>();
    private final Map<UUID, Component> listNames = new HashMap<>();

    /**
     * @param displayRole reads a player's current display role; called from chat threads too
     */
    public RoleDisplay(Messages messages, boolean chat, boolean tabList, Function<UUID, Optional<RoleDefinition>> displayRole) {
        this.messages = messages;
        this.chat = chat;
        this.tabList = tabList;
        this.displayRole = displayRole;
    }

    /** Decorates the sender's name for every viewer. Runs after games set their renderer. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!chat) return;
        var role = displayRole.apply(event.getPlayer().getUniqueId());
        if (role.isEmpty()) return;
        Component prefix = prefix(role.get());
        ChatRenderer previous = event.renderer();
        event.renderer((source, name, message, viewer) -> previous.render(source, decorate(viewer, prefix, name), message, viewer));
    }

    /** Updates the player's tab-list name for their current display role. Call on the server thread. */
    public void update(Player player) {
        if (!tabList) return;
        UUID id = player.getUniqueId();
        Component ours = listNames.get(id);
        Component current = player.playerListName();
        boolean ownedByUs = ours == null ? current == null || current.equals(Component.text(player.getName())) : current.equals(ours);
        if (!ownedByUs) return;
        var role = displayRole.apply(id);
        if (role.isEmpty()) {
            if (ours != null) {
                player.playerListName(null);
                listNames.remove(id);
            }
            return;
        }
        Component next = decorate(player, prefix(role.get()), Component.text(player.getName()));
        if (next.equals(ours)) return;
        player.playerListName(next);
        listNames.put(id, next);
    }

    /** Forgets a departed player. */
    public void forget(Player player) {
        listNames.remove(player.getUniqueId());
    }

    /** Clears cached prefixes after the catalog changed. */
    public void catalogChanged() {
        prefixes.clear();
    }

    /** Restores the plain tab-list names this class set. Call on the server thread. */
    public void clear(Collection<? extends Player> online) {
        for (Player player : online) {
            Component ours = listNames.remove(player.getUniqueId());
            if (ours != null && ours.equals(player.playerListName())) player.playerListName(null);
        }
        listNames.clear();
    }

    private Component prefix(RoleDefinition role) {
        return prefixes.computeIfAbsent(role.prefix(), messages::parse);
    }

    private Component decorate(Audience viewer, Component prefix, Component name) {
        return messages.translate(viewer, FORMAT_KEY, Placeholder.component("role", prefix), Placeholder.component("name", name));
    }
}
