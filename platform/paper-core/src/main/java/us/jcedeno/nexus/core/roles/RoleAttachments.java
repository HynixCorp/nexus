package us.jcedeno.nexus.core.roles;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.Plugin;

/**
 * Owns one permission attachment per online player that holds the player's network role bundle. Only this
 * plugin's attachment is replaced or removed, so attachments from other plugins, such as a survival world's
 * owner and admin grants, keep working alongside it. Use from the server thread.
 */
public final class RoleAttachments {
    private record Grant(Set<String> nodes, PermissionAttachment attachment) { }

    private final Plugin plugin;
    private final Map<UUID, Grant> grants = new HashMap<>();

    /** Creates attachments owned by {@code plugin}. */
    public RoleAttachments(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Grants exactly {@code nodes} through this plugin's attachment, replacing an earlier bundle. An empty bundle
     * removes the attachment.
     *
     * @return whether the player's grants changed
     */
    public boolean apply(Player player, Set<String> nodes) {
        UUID id = player.getUniqueId();
        Grant current = grants.get(id);
        if (current == null ? nodes.isEmpty() : current.nodes().equals(nodes)) return false;
        if (current != null) detach(player, current.attachment());
        if (nodes.isEmpty()) {
            grants.remove(id);
        } else {
            PermissionAttachment attachment = player.addAttachment(plugin);
            nodes.forEach(node -> attachment.setPermission(node, true));
            grants.put(id, new Grant(Set.copyOf(nodes), attachment));
        }
        player.updateCommands();
        return true;
    }

    /** Removes the player's role attachment, for example when they leave. */
    public void remove(Player player) {
        Grant current = grants.remove(player.getUniqueId());
        if (current != null) detach(player, current.attachment());
    }

    /** The nodes currently granted to a player, empty when none. */
    public Set<String> granted(UUID player) {
        Grant current = grants.get(player);
        return current == null ? Set.of() : current.nodes();
    }

    /** Removes every attachment from the given online players and forgets the rest. */
    public void clear(Collection<? extends Player> online) {
        online.forEach(this::remove);
        grants.clear();
    }

    private static void detach(Player player, PermissionAttachment attachment) {
        try {
            player.removeAttachment(attachment);
        } catch (IllegalArgumentException alreadyRemoved) {
            // The server dropped the attachment with the player's session.
        }
    }
}
