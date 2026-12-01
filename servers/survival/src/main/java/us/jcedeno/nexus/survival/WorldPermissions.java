package us.jcedeno.nexus.survival;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.Plugin;

/** Owns only this plugin's grants and replaces them when a player's world role changes. */
final class WorldPermissions {
    private record Grant(Roles.Role role, PermissionAttachment attachment) {}
    private final Map<UUID, Grant> grants = new HashMap<>();

    void apply(Plugin plugin, Player player, Roles.Role role) {
        UUID id = player.getUniqueId();
        Grant current = grants.get(id);
        if (!role.managesWorld()) {
            remove(player);
            return;
        }
        if (current != null && current.role() == role) return;
        if (current != null) player.removeAttachment(current.attachment());
        var attachment = player.addAttachment(plugin);
        role.permissions().forEach(node -> attachment.setPermission(node, true));
        grants.put(id, new Grant(role, attachment));
        player.updateCommands();
    }

    void remove(Player player) {
        var current = grants.remove(player.getUniqueId());
        if (current != null) {
            player.removeAttachment(current.attachment());
            player.updateCommands();
        }
    }
}
