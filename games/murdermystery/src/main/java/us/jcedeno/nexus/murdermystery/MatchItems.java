package us.jcedeno.nexus.murdermystery;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/** Gives the match sole control of marked weapons, ammunition and ability items. */
final class MatchItems {
    enum Kind {
        KNIFE(Material.IRON_SWORD, 1), BOW(Material.BOW, 2), SPRINT(Material.FEATHER, 3),
        DECOY(Material.ECHO_SHARD, 4), TRACKER(Material.COMPASS, 8), ARROW(Material.ARROW, 9);

        final Material material;
        final int slot;

        Kind(Material material, int slot) {
            this.material = material;
            this.slot = slot;
        }
    }

    private final NamespacedKey key;

    MatchItems(Plugin plugin) {
        key = new NamespacedKey(plugin, "match-item");
    }

    ItemStack make(Kind kind, Component name) {
        var item = new ItemStack(kind.material);
        item.editMeta(meta -> {
            meta.displayName(name);
            meta.setUnbreakable(true);
            meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, kind.name());
        });
        return item;
    }

    boolean is(ItemStack item, Kind kind) {
        return item != null && item.getType() == kind.material && item.hasItemMeta()
            && kind.name().equals(item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING));
    }

    void remove(Player player, Kind kind) {
        if (is(player.getInventory().getItem(kind.slot), kind)) {
            player.getInventory().setItem(kind.slot, null);
        }
    }
}
